package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * SXDL 未命中后的 LLM 闲聊兜底。
 */
class ChatFallbackService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  personNoteLookup: (String, Long) => Task[Option[String]] = (_, _) => ZIO.succeed(None),
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[ChatFallbackService])

  def maybeReply(event: ChatMessage): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) ZIO.unit
    else if (c.apiKey.isBlank) {
      ZIO.succeed(logger.debug("LLM 闲聊已启用但未配置 api_key，跳过"))
    } else {
      runReply(event, c).catchAll { err =>
        ZIO.succeed(logger.warning(s"LLM 闲聊兜底失败：${err.getMessage}"))
      }
    }
  }

  private def runReply(event: ChatMessage, c: LlmChatConfig): Task[Unit] = {
    val chat = ChatInfo(event)
    for {
      history <- JamContext.messagePool.lasts(event, c.contextSize, 1)
      note <- personNoteLookup(chat.chatType, event.senderId)
      prompt = ChatPromptBuilder.build(
        persona = c.persona,
        history = history.filterNot(_.messageId == event.messageId),
        current = event,
        botSelfId = event.selfId,
        personNote = note,
      )
      reply <- client.complete(prompt.system, prompt.user)
      cleaned = sanitizeReply(reply)
      _ <-
        if (cleaned.isEmpty) ZIO.succeed(logger.debug("LLM 返回空内容，跳过发送"))
        else
          ZIO.attempt(event.respond(cleaned)).unit *>
            JamContext.messagePool.recordAPlaceholder(event, "LLM闲聊兜底").unit
    } yield ()
  }

  private def sanitizeReply(raw: String): String =
    raw
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .take(4)
      .mkString("\n")
      .take(500)
}

object ChatFallbackService {
  val shared: ChatFallbackService = new ChatFallbackService()
}
