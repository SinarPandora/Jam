package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{JamContext, PersonNotesPool}
import zio.{Task, ZIO}

/**
 * 自动人物记忆：闲聊开口后攒批，达阈值再 LLM 合并写入 person_notes。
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
    if (!c.enabled || !c.autoPersonMemory || c.apiKey.isBlank) ZIO.unit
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
    else
      for {
        prior <- notes.getNote(senderId)
        prompt = PersonMemoryMerge.buildPrompt(prior, usable, c.personMemoryPrompt)
        raw <- client.complete(
          prompt.system,
          prompt.user,
          maxTokensOverride = Some(math.max(80, math.min(220, c.maxTokens * 2))),
          webSearch = false,
        )
        merged = PersonMemoryMerge.sanitizeNote(raw)
        _ <-
          if (merged.isEmpty)
            ZIO.succeed(logger.debug(s"人物记忆合并为空，跳过 sender=$senderId"))
          else
            notes.upsertNote(senderId, merged) *>
              ZIO.succeed(logger.debug(s"人物记忆已更新 sender=$senderId len=${merged.length}"))
      } yield ()
  }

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
