package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.database.PersonNoteFactRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.social.SocialMemoryService
import o.lartifa.jam.pool.{ChatEventSummaryPool, JamContext, PersonNotesPool}
import zio.{Task, ZIO}

import java.time.LocalDateTime

/**
 * 夜间 dreaming：就寝后整理开闲聊会话的近期片段 → 事件摘要，
 * 顺带折叠/合并人物笔记里的近义重复，并向主人推送梦境。
 * topic_card 模式下改跑 B 区社交、C 区喜好与 D 区网感夜间整理，不再读写旧 person_note。
 * 睡觉时 BotMode 已切走 SXDL/LLM 热路径；此处只跑后台整理。
 */
class LlmDreamService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  eventPool: ChatEventSummaryPool = ChatEventSummaryPool.shared,
  notes: PersonNotesPool = PersonNotesPool.shared,
  social: SocialMemoryService = SocialMemoryService.shared,
  preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  netSense: NetSenseMemoryService = NetSenseMemoryService.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[LlmDreamService])

  def runNightly(): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) {
      ZIO.succeed(logger.debug("夜间做梦跳过：未启用"))
    } else {
      val chats = LlmChatSessionGate.snapshot.flatMap(ChatInfo.parseKey)
      val topicCardMode = c.memoryEngine == "topic_card"
      // 推梦 / B·C 区整理仍要 autoDream + reflect 密钥；D 区规则兜底不依赖密钥
      val dreamReady = c.autoDream && !c.resolvedReflectApiKey.isBlank
      for {
        _ <-
          if (topicCardMode) {
            val d = netSense.runNightlyMaintenance()
            if (dreamReady)
              social.runNightlyMaintenance() *> preference.runNightlyMaintenance() *> d
            else d
          } else if (dreamReady) collapsePersonNotesCheap(c)
          else ZIO.unit
        logs <-
          if (!dreamReady)
            ZIO.succeed(logger.debug("夜间做梦跳过推送：未开做梦或无密钥")).as(Nil: List[String])
          else if (chats.isEmpty)
            ZIO.succeed(logger.debug("夜间做梦：无开闲聊会话")).as(Nil: List[String])
          else if (topicCardMode)
            // topic_card 会话事件摘要已由话题卡旁听接管；夜间只保留推送壳
            ZIO.succeed(Nil: List[String])
          else
            ZIO.foreach(chats)(maintainChat(_, c)).map(_.flatten)
        _ <- if (dreamReady && !topicCardMode) consolidatePersonNotes(c) else ZIO.unit
        _ <- if (dreamReady) pushDream(logs, c) else ZIO.unit
      } yield ()
    }
  }

  /** 先用规则折叠包含/改写重复，不调模型。 */
  private def collapsePersonNotesCheap(c: LlmChatConfig): Task[Unit] =
    notes
      .collapseAllNearDuplicates(c.personSuppressTtlMs)
      .flatMap { n =>
        if (n <= 0) ZIO.unit
        else ZIO.succeed(logger.debug(s"夜间人物笔记规则折叠：$n 条"))
      }
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"夜间人物笔记规则折叠失败：${err.getMessage}"))
      }

  /**
   * 对仍可能有语义重复的说话人调一次 LLM：无新聊天，只合并改写项。
   * 条目少于 2 条的跳过。
   */
  private def consolidatePersonNotes(c: LlmChatConfig): Task[Unit] =
    notes.listAllFacts
      .flatMap { all =>
        val groups = all.groupBy(_.senderId).toList
        ZIO.foreachDiscard(groups) { case (senderId, facts) =>
          if (facts.size < 2) ZIO.unit
          else
            consolidateOne(senderId, facts, c).catchAll { err =>
              ZIO.succeed(logger.debug(s"夜间人物笔记合并 sender=$senderId 失败：${err.getMessage}"))
            }
        }
      }
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"夜间人物笔记合并失败：${err.getMessage}"))
      }

  private def consolidateOne(
    senderId: Long,
    facts: List[PersonNoteFactRecord],
    c: LlmChatConfig,
  ): Task[Unit] = {
    val now = LocalDateTime.now()
    val existingLines =
      facts.map(f => PersonMemoryMerge.formatExistingFact(f.kind, f.content, f.source))
    val prompt = PersonNoteConsolidate.buildPrompt(existingLines)
    for {
      raw <- client.complete(
        prompt.system,
        prompt.user,
        webSearch = false,
        reflect = true,
      )
      drafts0 = PersonMemoryMerge.parseFacts(raw)
      drafts = retainMasters(facts, drafts0)
      viewsBefore =
        facts.map { f =>
          PersonNoteLifecycle.FactView(f.id, f.content, f.kind, f.source, f.lastConfirmedAt)
        }
      _ <-
        if (drafts.isEmpty || PersonNoteConsolidate.sameFactSet(viewsBefore, drafts))
          ZIO.unit
        else
          notes.replaceFacts(senderId, drafts, now) *>
            ZIO.succeed(
              logger.debug(
                s"夜间人物笔记已合并 sender=$senderId before=${facts.size} after=${drafts.size}",
              ),
            )
    } yield ()
  }

  /** 模型若丢掉 master 条，从库里补回。 */
  private def retainMasters(
    existing: List[PersonNoteFactRecord],
    drafts: List[PersonMemoryMerge.DraftFact],
  ): List[PersonMemoryMerge.DraftFact] = {
    val masters =
      existing.filter(f => PersonNoteKinds.normalizeSource(f.source) == PersonNoteKinds.SourceMaster)
    if (masters.isEmpty) drafts
    else {
      val missing =
        masters.filterNot { m =>
          drafts.exists { d =>
            PersonNoteKinds.normalizeKind(d.kind) == PersonNoteKinds.normalizeKind(m.kind) &&
            (PersonNoteLifecycle.normalizeContentForDedupe(d.content) ==
              PersonNoteLifecycle.normalizeContentForDedupe(m.content) ||
              PersonNoteLifecycle.isNearDuplicateContent(d.content, m.content))
          }
        }
      if (missing.isEmpty) drafts
      else
        drafts ++ missing.map { m =>
          PersonMemoryMerge.DraftFact(
            kind = m.kind,
            content = m.content,
            source = PersonNoteKinds.SourceMaster,
          )
        }
    }
  }

  private def maintainChat(chat: ChatInfo, c: LlmChatConfig): Task[Option[String]] = {
    val take = math.max(4, c.dreamContextSize)
    JamContext.messagePool
      .lastsForChat(chat, take, 1)
      .flatMap { records =>
        val snippets = records.reverseIterator
          .map(r => Option(r.message).map(_.replace('\n', ' ').trim).getOrElse(""))
          .filter(_.nonEmpty)
          .take(take)
          .toList
        if (snippets.isEmpty) ZIO.succeed(None)
        else {
          val prompt =
            EventMemorySummarize.buildPrompt(snippets.map(s => s"记录：$s"), c.eventMemoryPrompt)
          client
            .complete(
              prompt.system,
              prompt.user,
              webSearch = false,
              reflect = true,
            )
            .flatMap { raw =>
              val summary = EventMemorySummarize.sanitizeSummary(raw)
              if (summary.isEmpty) ZIO.succeed(None)
              else
                eventPool.insertSummary(chat, summary, c.eventRetainMax).as(Some(s"${chat.serialize}：$summary"))
            }
        }
      }
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"夜间整理 ${chat.serialize} 失败：${err.getMessage}")).as(None)
      }
  }

  private def pushDream(logs: List[String], c: LlmChatConfig): Task[Unit] = {
    val usable = logs.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty)
      ZIO.succeed(logger.debug("夜间做梦：无可述片段，不推送"))
    else {
      val prompt = DreamNarrative.buildPrompt(usable, c.dreamPrompt)
      client
        .complete(
          prompt.system,
          prompt.user,
          webSearch = false,
          reflect = true,
        )
        .map(DreamNarrative.sanitizeDream(_))
        .flatMap { dream =>
          if (dream.isEmpty) ZIO.succeed(logger.debug("梦境为空，跳过推送"))
          else
            ZIO.attempt {
              MasterUtil.notifyMaster(s"%s，我刚才梦见：\n$dream")
            }.unit
        }
        .catchAll { err =>
          ZIO.succeed(logger.debug(s"梦境生成失败：${err.getMessage}"))
        }
    }
  }
}

object LlmDreamService {
  val shared: LlmDreamService = new LlmDreamService()
}
