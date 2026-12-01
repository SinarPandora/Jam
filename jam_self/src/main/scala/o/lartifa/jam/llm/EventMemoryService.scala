package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{ChatEventSummaryPool, JamContext}
import zio.{Task, ZIO}

/**
 * 会话事件记忆：闲聊开口后攒批摘要写入；开口前取最近几条注入 prompt。
 */
class EventMemoryService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  pool: ChatEventSummaryPool = ChatEventSummaryPool.shared,
  buffer: EventMemoryBuffer = new EventMemoryBuffer(),
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[EventMemoryService])

  def loadForPrompt(chat: ChatInfo): Task[String] = {
    val c = cfg()
    if (!c.enabled || !c.autoEventMemory) ZIO.succeed("")
    else
      pool
        .recentSummaries(chat, c.eventMemoryInjectLimit)
        .map(pool.formatForPrompt)
        .catchAll { err =>
          ZIO.succeed(logger.debug(s"事件记忆读取失败：${err.getMessage}")).as("")
        }
  }

  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = {
    val c = cfg()
    if (!c.enabled || !c.autoEventMemory || c.apiKey.isBlank) ZIO.unit
    else {
      val chat = ChatInfo(event)
      val line = formatLine(userText, botReply)
      buffer.observe(
        chatKey = chat.serialize,
        line = line,
        batchSize = c.eventMemoryBatchSize,
        batchMs = c.eventMemoryBatchMs.toLong,
      ) match {
        case None => ZIO.unit
        case Some(snippets) =>
          flush(chat, snippets, c)
            .catchAll { err =>
              ZIO.succeed(logger.debug(s"事件记忆摘要失败：${err.getMessage}"))
            }
            .forkDaemon
            .unit
      }
    }
  }

  private[llm] def flush(chat: ChatInfo, snippets: List[String], c: LlmChatConfig): Task[Unit] = {
    val usable = snippets.map(_.trim).filter(_.nonEmpty)
    if (usable.isEmpty) ZIO.unit
    else
      for {
        prompt <- ZIO.succeed(EventMemorySummarize.buildPrompt(usable, c.eventMemoryPrompt))
        raw <- client.complete(
          prompt.system,
          prompt.user,
          maxTokensOverride = Some(math.max(60, math.min(160, c.maxTokens * 2))),
          webSearch = false,
        )
        summary = EventMemorySummarize.sanitizeSummary(raw)
        _ <-
          if (summary.isEmpty)
            ZIO.succeed(logger.debug(s"事件摘要为空，跳过 ${chat.serialize}"))
          else
            pool.insertSummary(chat, summary) *>
              ZIO.succeed(logger.debug(s"事件摘要已写入 ${chat.serialize}"))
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

object EventMemoryService {
  val shared: EventMemoryService = new EventMemoryService()
}
