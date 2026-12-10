package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import org.json4s.jackson.JsonMethods.parse as parseJson
import org.json4s.{JArray, JBool, JObject, JString, JValue}
import zio.{Task, ZIO}

/**
 * 短裁判：真人这时会不会接，以及要不要认真想。失败、超时、看不懂都当不回。
 * 系统提示来自 [[LLMChatConfig.replyJudgePrompt]]，随 `!R` 重读。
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
      |不回：旁白、自言自语、别人正在互相接、你刚说过、硬插会打断；别人在跟其他人聊你、拿你开玩笑或第三人称提到你，并不是在叫你时，也不回；如果最近两分钟你已经连插了好几轮、对方只是起哄或反复互相甩锅逗你玩，也直接不回；明显插不上嘴或会打断别人正经连聊时，也不回。
      |回：短接、附和、吐槽、冷场后补一句很自然。
      |想：在问事实或立场，短接容易答歪。想不是多说话的理由。
      |不要为了接话而接话。短反应不是开口的理由。
      |沉默久了，只在话头空着或抛给你时才更该接。
      |""".stripMargin.trim

  val MultiLineDefaultPrompt: String =
    """你在决定群里这些待接话的线，各自要不要接话。把自己当成群里的真人，不是客服。
      |每条线分别输出一行，格式严格为「L编号: 动作」，动作只能是：不回、点一下、深追 或 深追(想)。
      |- 不回：旁白、自言自语、别人在互相聊、你刚说过太多、硬插会打断；别人在跟其他人聊你、拿你开玩笑或第三人称提到你，并不是在叫你时，也不回；起哄或反复互相甩锅逗你玩，也直接不回；明显插不上嘴或会打断别人正经连聊时，也不回。
      |- 点一下：顺嘴短接一句反应、吐槽或附和（十来个字以内）。
      |- 深追：认真顺着这条线往下聊一句有内容的话。
      |- 深追(想)：在问具体事实或立场，短接容易答歪，需要先想清楚再说。
      |全部输出「不回」完全正常，不要为了开口而凑数。每次最多只挑真正想接的那 1～3 条，其余写「不回」。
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
    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    // 时钟放对话后，避免每分钟打断 DeepSeek 前缀缓存
    s"""最近的聊天（每行都是「谁：说了什么」）：
       |$hist
       |
       |$turn
       |$scene$quiet$when
       |只输出：不回、回 或 想""".stripMargin
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    silenceHint: String = "",
    currentText: Option[String] = None,
    excludeMessageIds: Set[Long] = Set.empty,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  ): Task[Verdict] = {
    val c = cfg()
    val system =
      Option(c.replyJudgePrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val current = currentText.map(_.trim).filter(_.nonEmpty).getOrElse(Option(event.message).getOrElse(""))
    val drop = excludeMessageIds + event.messageId
    JamContext.messagePool
      .lasts(event, 10, 1)
      .orLogDefault("回复判决读取近期消息失败", Seq.empty)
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
          .completeAs("judge", system, user, maxTokensOverride = Some(16), webSearch = false)
          .map(raw => parse(raw).getOrElse(Verdict.Skip))
          .orLogDefault("回复判决调用失败", Verdict.Skip)
      }
  }

  private val LineVerdictRegex = """(?i)^\s*(?:[-*•]\s*)?(L?\d+)\s*[:：\-]\s*(.+)$""".r

  def parseSingleLineAction(raw: String, explicitThink: Boolean = false): Option[LineAction] = {
    val t = Option(raw).map(_.replaceAll("\\s+", "").toLowerCase).getOrElse("")
    if (t.isEmpty) None
    else if (t.contains("不回") || t.contains("不接") || t.contains("不想") || t == "skip" || t == "none")
      Some(LineAction.Skip)
    else if (t.contains("深追") || t.contains("deep")) {
      val think = explicitThink || t.contains("想") || t.contains("认真") || t.contains("think")
      Some(LineAction.Deep(think = think))
    } else if (t.contains("点一下") || t.contains("短") || t == "light")
      Some(LineAction.Light)
    else if (t.contains("想") || t.contains("认真"))
      Some(LineAction.Deep(think = true))
    else if (t.contains("回") || t.contains("接"))
      Some(LineAction.Light)
    else None
  }

  /**
   * 多线裁判输出解析：
   * 1. JSON（`[{"id":"L1","action":"点一下"}]` 或 `{"lines":[...]}`）
   * 2. 逐行标记（`L1: 深追(想)` / `L2: 点一下` / `L3: 不回`）
   * 3. 当只有 1 条候选线且命中旧单字格式（`回` / `想` / `不回`）时兼容回退
   * 4. 解析不到任何有效指令时返回空映射（由调用方当全不回处理）
   */
  def parseLines(raw: String, candidateIds: List[String]): Map[String, LineAction] = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    if (trimmed.isEmpty || candidateIds.isEmpty) Map.empty
    else {
      val allowed = candidateIds.toSet
      val fromJson = parseJsonLines(trimmed, allowed)
      if (fromJson.nonEmpty) fromJson
      else {
        val fromText = scala.collection.mutable.Map.empty[String, LineAction]
        trimmed.linesIterator.foreach { line =>
          line match {
            case LineVerdictRegex(rawId, rhs) =>
              val normId = normalizeLineId(rawId)
              if (allowed.contains(normId)) {
                parseSingleLineAction(rhs).foreach(act => fromText.put(normId, act))
              }
            case _ => ()
          }
        }
        if (fromText.nonEmpty) fromText.toMap
        else if (candidateIds.sizeIs == 1) {
          parse(trimmed) match {
            case Some(Verdict.Skip)  => Map(candidateIds.head -> LineAction.Skip)
            case Some(Verdict.Deep)  => Map(candidateIds.head -> LineAction.Deep(think = true))
            case Some(Verdict.Short) => Map(candidateIds.head -> LineAction.Deep(think = false))
            case None                => Map.empty
          }
        } else Map.empty
      }
    }
  }

  private def normalizeLineId(rawId: String): String = {
    val up = Option(rawId).map(_.trim.toUpperCase).getOrElse("")
    if (up.startsWith("L")) up else s"L$up"
  }

  private def parseJsonLines(raw: String, allowed: Set[String]): Map[String, LineAction] = {
    val stripped =
      raw
        .replaceAll("(?s)^```(?:json)?\\s*", "")
        .replaceAll("(?s)\\s*```$", "")
        .trim
    if (!stripped.startsWith("[") && !stripped.startsWith("{")) Map.empty
    else {
      val parsed = scala.util.Try(parseJson(stripped)).toOption
      val arr: List[JValue] = parsed match {
        case Some(JArray(items)) => items
        case Some(obj: JObject) =>
          (obj \ "lines") match {
            case JArray(items) => items
            case _             => Nil
          }
        case _ => Nil
      }
      arr.flatMap {
        case obj: JObject =>
          val idOpt = (obj \ "id") match {
            case JString(s) => Some(normalizeLineId(s)).filter(allowed.contains)
            case _          => None
          }
          val actionStrOpt = (obj \ "action") match {
            case JString(s) => Some(s)
            case _          => None
          }
          val thinkFlag = (obj \ "think") match {
            case JBool(b) => b
            case _        => false
          }
          for {
            id <- idOpt
            actionStr <- actionStrOpt
            action <- parseSingleLineAction(actionStr, explicitThink = thinkFlag)
          } yield id -> action
        case _ => None
      }.toMap
    }
  }

  def resolveMultiLineSystemPrompt(configured: String): String = {
    val trimmed = Option(configured).map(_.trim).filter(_.nonEmpty)
    trimmed match {
      case None => MultiLineDefaultPrompt
      case Some(s) if s == DefaultPrompt => MultiLineDefaultPrompt
      case Some(s) if s.contains("点一下") || s.contains("深追") || s.contains("L1") => s
      case Some(legacyCustom) =>
        s"""$legacyCustom
           |
           |【多候选线输出格式】
           |对下面给出的每条候选线（L1、L2…），逐行输出「L编号: 动作」，动作只能是：不回、点一下、深追 或 深追(想)。全部不回也完全正常。""".stripMargin
    }
  }

  def buildLinesUser(
    historyLines: Seq[String],
    candidates: List[TopicLineGrouper.CandidateLine],
    silence: String = "",
    clockHint: String = ClockHint.line(),
  ): String = {
    val hist =
      if (historyLines.isEmpty) "(暂无更早的聊天)"
      else historyLines.mkString("\n")
    val quiet = Option(silence).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    val candBlock = candidates.map(c => s"[${c.id}] ${c.summaryLine}").mkString("\n")
    s"""最近的聊天背景（每行都是「谁：说了什么」）：
       |$hist
       |
       |待判断是否接话的未接话线：
       |$candBlock$quiet$when
       |请逐行输出每条线的判断（格式「L编号: 动作」，可选：不回、点一下、深追、深追(想)）：""".stripMargin
  }

  def decideLines(
    event: ChatMessage,
    candidates: List[TopicLineGrouper.CandidateLine],
    silenceHint: String = "",
    excludeMessageIds: Set[Long] = Set.empty,
    historyOverride: Option[Seq[MessageRecord]] = None,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  ): Task[Map[String, LineAction]] = {
    if (candidates.isEmpty) ZIO.succeed(Map.empty)
    else {
      val c = cfg()
      val system = resolveMultiLineSystemPrompt(c.replyJudgePrompt)
      val drop = excludeMessageIds + event.messageId
      val fetchHistory =
        historyOverride match {
          case Some(h) => ZIO.succeed(h)
          case None    => JamContext.messagePool.lasts(event, 12, 1).orLogDefault("多线判决读取近期消息失败", Seq.empty)
        }
      fetchHistory.flatMap { history =>
        val usable = ChatPromptBuilder.forPrompt(history.filterNot(record => drop.contains(record.messageId)))
        val collapsed = ChatPromptBuilder.collapseConsecutiveBotTurns(usable, event.selfId).take(6)
        val nameOf =
          ChatFallbackService.senderNameResolver(usable, event.selfId, JamConfig.config.name)
        val byMsgId =
          usable.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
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
        val burst = burstLine(usable, event.selfId)
        val combinedHint = Seq(silenceHint, burst).map(_.trim).filter(_.nonEmpty).mkString("\n")
        val user = buildLinesUser(lines, candidates, combinedHint)
        client
          .completeAs("judge_lines", system, user, maxTokensOverride = Some(64), webSearch = false)
          .map(raw => parseLines(raw, candidates.map(_.id)))
          .orLogDefault("多线判决调用失败", Map.empty)
      }
    }
  }
}
