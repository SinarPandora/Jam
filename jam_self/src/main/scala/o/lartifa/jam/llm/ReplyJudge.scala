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
      |会接：有人在问你、话头抛给你、冷场后补一句很自然。
      |不接：旁白、自言自语、别人正在互相接、你刚说过、硬插会打断。
      |不要为了接话而接话。短反应不是开口的理由。
      |沉默久了，只在话头空着或抛给你时才更该接。
      |""".stripMargin.trim

  /**
   * 整段里先认「不回 / 不接」，再认「回 / 接」。
   * 看不懂当不回由调用方处理。
   */
  def parse(raw: String): Option[Boolean] = {
    val t = Option(raw).map(_.replaceAll("\\s+", "")).getOrElse("")
    if (t.isEmpty) None
    else if (t.contains("不回") || t.contains("不接")) Some(false)
    else if (t.contains("回") || t.contains("接")) Some(true)
    else None
  }

  /** 给裁判看的沉默提示。刚说过倾向不回，久未开口倾向可接。 */
  def silenceLine(humanSinceSpoke: Int, everSpoke: Boolean): String =
    if (!everSpoke) "你这轮还没开口。"
    else if (humanSinceSpoke <= 1) "你刚说过话。"
    else s"你已经连续 $humanSinceSpoke 句没有说话。"

  def buildUser(
    historyLines: Seq[String],
    current: String,
    lull: Boolean,
    silence: String = "",
  ): String = {
    val scene = if (lull) "群里静了一会儿，没人接话。" else "有人刚说了一句。"
    val hist =
      if (historyLines.isEmpty) "(暂无更早的聊天)"
      else historyLines.mkString("\n")
    val quiet = Option(silence).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    s"""最近的聊天：
       |$hist
       |
       |对方刚说：${Option(current).getOrElse("")}
       |$scene$quiet
       |只输出：回 或 不回""".stripMargin
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    silenceHint: String = "",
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
        val user = buildUser(lines, Option(event.message).getOrElse(""), lull, silenceHint)
        client
          .complete(system, user, maxTokensOverride = Some(16), webSearch = false)
          .map(raw => parse(raw).getOrElse(false))
          .catchAll(_ => ZIO.succeed(false))
      }
  }
}
