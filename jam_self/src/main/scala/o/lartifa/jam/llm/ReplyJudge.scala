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

  /**
   * 刚回过别人、窗口还没过、这句又不是那个人说的，就提醒裁判别接旁白。
   * 静音补话不要加这句。
   */
  def asideLine(
    lastSenderId: Long,
    currentSenderId: Long,
    lastSpokeMs: Long,
    nowMs: Long,
    attentionMs: Long,
  ): String = {
    val active =
      attentionMs > 0 &&
        lastSenderId > 0 &&
        lastSpokeMs > 0 &&
        lastSenderId != currentSenderId &&
        nowMs >= lastSpokeMs &&
        nowMs - lastSpokeMs < attentionMs
    if (active) "你刚在回另一个人。这句不是那个人说的，旁白就别接。"
    else ""
  }

  def buildUser(
    historyLines: Seq[String],
    current: String,
    lull: Boolean,
    silence: String = "",
    speaker: String = "对方",
  ): String = {
    val scene = if (lull) "群里静了一会儿，没人接话。" else "有人刚说了一句。"
    val hist =
      if (historyLines.isEmpty) "(暂无更早的聊天)"
      else historyLines.mkString("\n")
    val quiet = Option(silence).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    val said = Option(current).getOrElse("")
    val who = Option(speaker).map(_.trim).filter(_.nonEmpty).getOrElse("对方")
    val turn =
      if (said.contains('\n')) s"$who 连着说：$said"
      else s"$who：$said"
    s"""最近的聊天（每行都是「谁：说了什么」）：
       |$hist
       |
       |$turn
       |$scene$quiet
       |只输出：回 或 不回""".stripMargin
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    silenceHint: String = "",
    currentText: Option[String] = None,
    excludeMessageIds: Set[Long] = Set.empty,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  ): Task[Boolean] = {
    val c = cfg()
    val system =
      Option(c.replyJudgePrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val current = currentText.map(_.trim).filter(_.nonEmpty).getOrElse(Option(event.message).getOrElse(""))
    val drop = excludeMessageIds + event.messageId
    JamContext.messagePool
      .lasts(event, 8, 1)
      .catchAll(_ => ZIO.succeed(Seq.empty))
      .flatMap { history =>
        val lines = ChatPromptBuilder
          .forPrompt(history.filterNot(record => drop.contains(record.messageId)))
          .reverseIterator
          .map(r => ChatPromptBuilder.formatRecord(r, event.selfId))
          .toList
        val user = buildUser(lines, current, lull, silenceHint, speaker = ChatPromptBuilder.speakerOf(event))
        client
          .complete(system, user, maxTokensOverride = Some(16), webSearch = false)
          .map(raw => parse(raw).getOrElse(false))
          .catchAll(_ => ZIO.succeed(false))
      }
  }
}
