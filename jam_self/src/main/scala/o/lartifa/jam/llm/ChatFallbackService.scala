package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.onebot.domain.{ChatMessage, PrivateMessage}
import o.lartifa.jam.pool.{ExpressionJargonPool, JamContext, PersonNotesPool, SemanticEmojiPool}
import zio.{Task, ZIO}

import java.security.SecureRandom

/**
 * SXDL 未命中后的 LLM 闲聊兜底（含防抖 / 专用频率）。
 */
class ChatFallbackService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  debouncer: ChatDebouncer = ChatDebouncer.shared,
  personNoteLookup: (String, Long) => Task[Option[String]] = (_, _) => ZIO.succeed(None),
  random: SecureRandom = new SecureRandom(),
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[ChatFallbackService])

  def maybeReply(event: ChatMessage): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) ZIO.unit
    else if (c.apiKey.isBlank) {
      ZIO.succeed(logger.debug("LLM 闲聊已启用但未配置 api_key，跳过"))
    } else {
      val chat = ChatInfo(event)
      val key = chat.serialize
      val immediate = shouldReplyImmediately(event, c)
      if (!immediate && !passFrequency(c.replyFrequency)) {
        ZIO.succeed(logger.debug("LLM 闲聊受 reply_frequency 影响被跳过"))
      } else {
        val delay = if (immediate) 0L else c.debounceMs.toLong
        val work = runReply(event, c).catchAll { err =>
          ZIO.succeed(logger.warning(s"LLM 闲聊兜底失败：${err.getMessage}"))
        }
        debouncer.schedule(key, delay)(work)
      }
    }
  }

  private def shouldReplyImmediately(event: ChatMessage, c: LlmChatConfig): Boolean = {
    val isPrivate = event.isInstanceOf[PrivateMessage]
    val atBot = event.message != null && event.message.contains(Cq.At(event.selfId).toCq)
    (c.immediateOnPrivate && isPrivate) || (c.immediateOnAt && atBot)
  }

  private def passFrequency(frequency: Int): Boolean =
    frequency >= 100 || (frequency > 0 && random.nextInt(100) < frequency)

  private def runReply(event: ChatMessage, c: LlmChatConfig): Task[Unit] = {
    val chat = ChatInfo(event)
    for {
      history <- JamContext.messagePool.lasts(event, c.contextSize, 1)
      note <- personNoteLookup(chat.chatType, event.senderId)
      hist = history.filterNot(_.messageId == event.messageId)
      expr <-
        if (c.useExpression)
          ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)
        else ZIO.succeed("")
      jargon <-
        if (c.useJargon)
          ExpressionJargonPool.shared.matchJargonHints(
            chat,
            hist.map(_.message) :+ Option(event.message).getOrElse(""),
          )
        else ZIO.succeed("")
      focus <- FocusGroups.siblingContextBlock(chat, c.focusGroups, c.focusContextSize)
      prompt = ChatPromptBuilder.build(
        persona = c.persona,
        history = hist,
        current = event,
        botSelfId = event.selfId,
        personNote = note,
        expressionHabits = expr,
        jargonHints = jargon,
        focusContext = focus,
      )
      reply <- client.complete(prompt.system, prompt.user)
      cleaned = sanitizeReply(reply)
      emoji <-
        if (cleaned.isEmpty || !c.appendEmoji) ZIO.succeed(None)
        else SemanticEmojiPool.shared.pickForText(cleaned)
      outbound = emoji.map(e => s"$cleaned\n$e").getOrElse(cleaned)
      _ <-
        if (cleaned.isEmpty) ZIO.succeed(logger.debug("LLM 返回空内容，跳过发送"))
        else
          ZIO.attempt(event.respond(outbound)).unit *>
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
  val shared: ChatFallbackService = new ChatFallbackService(
    personNoteLookup = (_, senderId) => PersonNotesPool.shared.getNote(senderId),
  )
}
