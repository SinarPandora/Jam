package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 短裁判：真人这时会不会接，以及要不要认真想。失败、超时、看不懂都当不回。
 * 系统提示来自 [[LlmChatConfig.replyJudgePrompt]]，随 `!R` 重读。
 */
object ReplyJudge {

  sealed trait Verdict
  object Verdict {
    case object Skip extends Verdict
    case object Short extends Verdict
    case object Deep extends Verdict
  }

  val DefaultPrompt: String =
    """你在决定要不要接话。把自己当成群里的真人，不是客服。
      |只输出一个词：不回、回 或 想。
      |不回：旁白、自言自语、别人正在互相接、你刚说过、硬插会打断；别人在跟其他人聊你、拿你开玩笑或第三人称提到你，并不是在叫你时，也不回；如果最近两分钟你已经连插了好几轮、对方只是起哄或反复互相甩锅逗你玩，也直接不回。
      |回：短接、附和、吐槽、冷场后补一句很自然。
      |想：在问事实或立场，短接容易答歪；或者对方在反讽、下套、偷换概念、开跨话题暗梗，以及多人同时说话容易会错意时，先想清楚再接话。想不是多说话的理由。
      |不要为了接话而接话。短反应不是开口的理由。
      |沉默久了，只在话头空着或抛给你时才更该接。
      |""".stripMargin.trim

  /**
   * 整段里先认「不回 / 不接 / 不想」，再认「想 / 认真」，最后认「回 / 接」。
   * 看不懂由调用方处理。
   */
  def parse(raw: String): Option[Verdict] = {
    val t = Option(raw).map(_.replaceAll("\\s+", "")).getOrElse("")
    if (t.isEmpty) None
    else if (t.contains("不回") || t.contains("不接") || t.contains("不想")) Some(Verdict.Skip)
    else if (t.contains("想") || t.contains("认真")) Some(Verdict.Deep)
    else if (t.contains("回") || t.contains("接")) Some(Verdict.Short)
    else None
  }

  /** 历史里自己最近占比过高时给裁判的冷却提醒。 */
  def burstLine(history: Seq[o.lartifa.jam.database.MessageRecord], selfId: Long): String = {
    if (selfId <= 0L) ""
    else {
      val botCount =
        ChatPromptBuilder
          .collapseConsecutiveBotTurns(ChatPromptBuilder.forPrompt(history), selfId)
          .count(_.senderId == selfId)
      if (botCount >= 3) "最近几条里你已经连插了好几轮话，不是正经叫你别凑热闹。"
      else ""
    }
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
    clockHint: String = ClockHint.line(),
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
    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"$s\n").getOrElse("")
    s"""${when}最近的聊天（每行都是「谁：说了什么」）：
       |$hist
       |
       |$turn
       |$scene$quiet
       |只输出：不回、回 或 想""".stripMargin
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    silenceHint: String = "",
    currentText: Option[String] = None,
    excludeMessageIds: Set[Long] = Set.empty,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  ): Task[Verdict] = {
    val c = cfg()
    val system =
      Option(c.replyJudgePrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val current = currentText.map(_.trim).filter(_.nonEmpty).getOrElse(Option(event.message).getOrElse(""))
    val drop = excludeMessageIds + event.messageId
    JamContext.messagePool
      .lasts(event, 10, 1)
      .catchAll(_ => ZIO.succeed(Seq.empty))
      .flatMap { history =>
        val usable = ChatPromptBuilder.forPrompt(history.filterNot(record => drop.contains(record.messageId)))
        val collapsed = ChatPromptBuilder.collapseConsecutiveBotTurns(usable, event.selfId).take(8)
        val nameOf =
          ChatFallbackService.senderNameResolver(usable, event.selfId, JamConfig.config.name)
        val byMsgId =
          usable.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
        val shownCurrent = ReplyExpand.expandMentions(current, nameOf)
        val lines = collapsed.reverseIterator
          .map { r =>
            val expandedMsg = ReplyExpand.expand(
              Option(r.message).getOrElse(""),
              id =>
                byMsgId.get(id).map { q =>
                  val qWho = Option(q.senderName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${q.senderId}")
                  ReplyExpand.formatQuote(qWho, Option(q.message).getOrElse(""))
                },
            )
            val shown = r.copy(message = ReplyExpand.expandMentions(expandedMsg, nameOf))
            ChatPromptBuilder.formatRecord(shown, event.selfId)
          }
          .toList
        val burst = if (lull) "" else burstLine(usable, event.selfId)
        val combinedHint = Seq(silenceHint, burst).map(_.trim).filter(_.nonEmpty).mkString("\n")
        val user = buildUser(lines, shownCurrent, lull, combinedHint, speaker = ChatPromptBuilder.speakerOf(event))
        client
          .complete(system, user, maxTokensOverride = Some(16), webSearch = false)
          .map(raw => parse(raw).getOrElse(Verdict.Skip))
          .catchAll(_ => ZIO.succeed(Verdict.Skip))
      }
  }
}
