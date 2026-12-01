package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 短裁判：真人这时会不会接。失败、超时、看不懂都当不回。
 * 系统提示来自 [[LlmChatConfig.replyJudgePrompt]]，随 `!R` 重读。
 */
object ReplyJudge {

  val DefaultPrompt: String =
    """你在决定要不要接话。把自己当成群里的真人，不是客服。
      |只输出一个词：回 或 不回。
      |会接：有人在问你、在等你、话头抛给你、冷场后补一句很自然。
      |不接：别人在互相聊、你刚说过、硬插会打断、没什么好补的。
      |""".stripMargin.trim

  /** `不…` 优先于 `回` / `接` */
  def parse(raw: String): Option[Boolean] = {
    val t = Option(raw).getOrElse("").trim
    if (t.isEmpty) None
    else if (t.startsWith("不")) Some(false)
    else if (t.startsWith("回") || t.startsWith("接")) Some(true)
    else None
  }

  def buildUser(historyLines: Seq[String], current: String, lull: Boolean): String = {
    val scene = if (lull) "群里静了一会儿，没人接话。" else "有人刚说了一句。"
    val hist =
      if (historyLines.isEmpty) "(暂无更早的聊天)"
      else historyLines.mkString("\n")
    s"""最近的聊天：
       |$hist
       |
       |对方刚说：${Option(current).getOrElse("")}
       |$scene
       |只输出：回 或 不回""".stripMargin
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  ): Task[Boolean] = {
    val c = cfg()
    val system =
      Option(c.replyJudgePrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    JamContext.messagePool
      .lasts(event, 8, 1)
      .catchAll(_ => ZIO.succeed(Seq.empty))
      .flatMap { history =>
        val lines = ChatPromptBuilder
          .forPrompt(history.filterNot(_.messageId == event.messageId))
          .reverseIterator
          .map(r => ChatPromptBuilder.formatRecord(r, event.selfId))
          .toList
        val user = buildUser(lines, Option(event.message).getOrElse(""), lull)
        client
          .complete(system, user, maxTokensOverride = Some(16), webSearch = false)
          .map(raw => parse(raw).getOrElse(false))
          .catchAll(_ => ZIO.succeed(false))
      }
  }
}
