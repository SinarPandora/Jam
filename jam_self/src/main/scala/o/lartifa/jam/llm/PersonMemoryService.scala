package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.database.PersonNoteFactRecord
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{JamContext, PersonNotesPool}
import zio.{Task, ZIO}

import java.time.LocalDateTime

/**
 * 自动人物记忆：闲聊开口后攒批，达阈值再 LLM 合并写入结构化 person_note_facts。
 */
class PersonMemoryService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  notes: PersonNotesPool = PersonNotesPool.shared,
  buffer: PersonMemoryBuffer = new PersonMemoryBuffer(),
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[PersonMemoryService])

  /**
   * 在已成功发出闲聊回复后调用。冲刷若触发，fork 后台合并，不拖慢发话。
   */
  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = {
    val c = cfg()
    if (!c.enabled || !c.autoPersonMemory || c.resolvedReflectApiKey.isBlank) ZIO.unit
    else {
      val line = formatLine(userText, botReply)
      buffer.observe(
        senderId = event.senderId,
        line = line,
        batchSize = c.personMemoryBatchSize,
        batchMs = c.personMemoryBatchMs.toLong,
      ) match {
        case None => ZIO.unit
        case Some(snippets) =>
          flush(event.senderId, snippets, c)
            .catchAll { err =>
              ZIO.succeed(logger.debug(s"人物记忆合并失败：${err.getMessage}"))
            }
            .forkDaemon
            .unit
      }
    }
  }

  private[llm] def flush(senderId: Long, snippets: List[String], c: LlmChatConfig): Task[Unit] = {
    val usable = snippets.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty) ZIO.unit
    else {
      val now = LocalDateTime.now()
      val grace = PersonNoteLifecycle.GraceMs(
        address = c.personGraceAddressMs,
        preference = c.personGracePreferenceMs,
        impression = c.personGraceImpressionMs,
      )
      for {
        _ <- notes.ensureMigrated(senderId, now)
        existing <- notes.listFacts(senderId)
        needles <- notes.activeSuppressNeedles(senderId, now)
        // 已误挂的全局主从句：不进合并上下文，合并后直接退役（管理员问题止血）
        badExisting =
          existing.filter { f =>
            PersonNoteKinds.normalizeSource(f.source) == PersonNoteKinds.SourceAuto &&
            PersonMemoryMerge.isBotGlobalMisattribution(f.content)
          }
        okExisting = existing.filterNot(f => badExisting.exists(_.id == f.id))
        existingLines = okExisting.map(f => PersonMemoryMerge.formatExistingFact(f.kind, f.content, f.source))
        prompt = PersonMemoryMerge.buildPrompt(existingLines, usable, needles, c.personMemoryPrompt)
        raw <- client.complete(
          prompt.system,
          prompt.user,
          webSearch = false,
          reflect = true,
        )
        drafts = PersonMemoryMerge.parseFacts(raw)
        incoming = drafts.map { d =>
          PersonNoteLifecycle.FactView(
            id = 0L,
            content = d.content,
            kind = d.kind,
            source = d.source,
            lastConfirmedAt = now,
          )
        }
        existingViews = okExisting.map(toView)
        applied = PersonNoteLifecycle.applyLifecycle(
          existing = existingViews,
          incoming = incoming,
          snippets = usable,
          needles = needles,
          grace = grace,
          now = now,
        )
        // 合并结果里保留 master：若模型丢掉了，从 existing 补回（除非已进 retired）
        withMaster = retainMasterFacts(existingViews, applied)
        withBadRetired =
          if (badExisting.isEmpty) withMaster
          else withMaster.copy(retired = withMaster.retired ++ badExisting.map(toView))
        _ <- notes.applyLifecycleResult(senderId, withBadRetired, c.personSuppressTtlMs, now)
        _ <- ZIO.succeed(
          logger.debug(
            s"人物记忆已更新 sender=$senderId kept=${withBadRetired.kept.size} retired=${withBadRetired.retired.size}",
          ),
        )
      } yield ()
    }
  }

  private def retainMasterFacts(
    existing: List[PersonNoteLifecycle.FactView],
    applied: PersonNoteLifecycle.ApplyResult,
  ): PersonNoteLifecycle.ApplyResult = {
    val retiredIds = applied.retired.map(_.id).toSet
    val keptContents = applied.kept.map(_.content.trim).toSet
    val missingMasters =
      existing.filter { f =>
        PersonNoteKinds.normalizeSource(f.source) == PersonNoteKinds.SourceMaster &&
        !retiredIds.contains(f.id) &&
        !keptContents.contains(f.content.trim)
      }
    if (missingMasters.isEmpty) applied
    else applied.copy(kept = applied.kept ++ missingMasters)
  }

  private def toView(f: PersonNoteFactRecord): PersonNoteLifecycle.FactView =
    PersonNoteLifecycle.FactView(
      id = f.id,
      content = f.content,
      kind = f.kind,
      source = f.source,
      lastConfirmedAt = f.lastConfirmedAt,
    )

  private def formatLine(userText: String, botReply: String): String = {
    val u = Option(userText).map(_.replace('\n', ' ').trim).getOrElse("")
    val b = Option(botReply).map(_.replace('\n', ' ').trim).getOrElse("")
    if (u.isEmpty && b.isEmpty) ""
    else if (b.isEmpty) s"对方：$u"
    else if (u.isEmpty) s"你：$b"
    else s"对方：$u / 你：$b"
  }
}

object PersonMemoryService {
  val shared: PersonMemoryService = new PersonMemoryService()
}
