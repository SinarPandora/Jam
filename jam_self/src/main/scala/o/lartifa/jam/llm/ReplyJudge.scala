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
      |先判断最后这句话是对谁说的（对我 / 对某位具体群友 / 对大家），再决定动作。
      |格式为「对象 | 动作」（例如：对杯子 | 不回、对大家 | 回、对我 | 想），或只输出一个词：不回、回 或 想。
      |不回：别人在定向找某位具体群友问话、要信息或办事（例如顺着对方刚提的事追问「群号有吗」「发我一下」「你几点到」等）且没叫你；旁白、自言自语、别人正在互相接、你刚说过、硬插会打断；别人在跟其他人聊你、拿你开玩笑或第三人称提到你，并不是在叫你时，也不回；如果最近两分钟你已经连插了好几轮、对方只是起哄或反复互相甩锅逗你玩，也直接不回；明显插不上嘴或会打断别人正经连聊时，也不回。
      |回：短接、附和、吐槽、冷场后补一句很自然；群友公开闲聊吐槽时只要自然也可以顺嘴接。
      |想：在问事实或立场，短接容易答歪。想不是多说话的理由。
      |不要为了接话而接话。短反应不是开口的理由。
      |沉默久了，只在话头空着或抛给你时才更该接。
      |""".stripMargin.trim

  val MultiLineDefaultPrompt: String =
    """你在决定群里这些待接话的线，各自要不要接话。把自己当成群里的真人，不是客服。
      |对每条线，先判断最后这句话是对谁说的（对我 / 对某位具体群友 / 对大家），再决定动作。
      |每条线分别输出一行，格式严格为「L编号: 对象 | 动作」，动作只能是：不回、点一下、深追 或 深追(想)。
      |例如：
      |L1: 对杯子 | 不回
      |L2: 对大家 | 点一下
      |L3: 对我 | 深追
      |- 不回：别人在定向找某位具体群友问话、要信息或办事（例如顺着对方刚提的事追问「群号有吗」「发我一下」「你几点到」等）且没叫你；旁白、自言自语、你刚说过太多、硬插会打断；别人在跟其他人聊你、拿你开玩笑或第三人称提到你，并不是在叫你时，也不回；起哄或反复互相甩锅逗你玩，也直接不回；明显插不上嘴或会打断别人正经连聊时，也不回。
      |- 点一下：顺嘴短接一句反应、吐槽或附和（十来个字以内）；群友互相吐槽、闲聊接梗时只要自然，也可以顺嘴点一下。
      |- 深追：认真顺着这条线往下聊一句有内容的话。
      |- 深追(想)：在问具体事实或立场，短接容易答歪，需要先想清楚再说。
      |全部输出「不回」完全正常，不要为了开口而凑数。每次最多只挑真正想接的那 1～3 条，其余写「不回」。
      |""".stripMargin.trim

  final case class ParsedLineDecision(
    action: LineAction,
    target: Option[String] = None,
  )

  private val DelimitedTargetRegex = """^\s*([^|｜→]+?)\s*(?:\||｜|→|->)\s*(.+?)\s*$""".r
  private val BracketedTargetRegex = """^\s*[\[\【\(（]\s*([^\]\】\)）]+?)\s*[\]\】\)）]\s*[:：\-]?\s*(.+?)\s*$""".r

  /**
   * 从「对杯子 | 不回」「[对大家] 点一下」等输出中剥离对象标签与动作正文，
   * 避免群友昵称包含「想」「回」「不回」时污染动作判定。
   */
  private[llm] def splitTargetAndAction(raw: String): (Option[String], String) = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    trimmed match {
      case DelimitedTargetRegex(target, actionPart) =>
        (Option(target.trim).filter(_.nonEmpty), actionPart.trim)
      case BracketedTargetRegex(target, actionPart) =>
        (Option(target.trim).filter(_.nonEmpty), actionPart.trim)
      case other =>
        (None, other)
    }
  }

  /**
   * 整段里先剥对象前缀，再先认「不回 / 不接 / 不想」，再认「想 / 认真」，最后认「回 / 接」。
   * 看不懂由调用方处理。
   */
  def parse(raw: String): Option[Verdict] =
    parseDetailed(raw).map(_._2)

  def parseDetailed(raw: String): Option[(Option[String], Verdict)] = {
    val (targetOpt, actionRaw) = splitTargetAndAction(raw)
    val t = actionRaw.replaceAll("\\s+", "")
    val verdict =
      if (t.isEmpty) None
      else if (t.contains("不回") || t.contains("不接") || t.contains("不想")) Some(Verdict.Skip)
      else if (t.contains("想") || t.contains("认真")) Some(Verdict.Deep)
      else if (t.contains("回") || t.contains("接")) Some(Verdict.Short)
      else None
    verdict.map(v => (targetOpt, v))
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
       |先判断对谁说，按「对象 | 动作」输出（或只输出：不回、回 或 想）""".stripMargin
  }

  private def collectNameIds(event: ChatMessage, usable: Seq[MessageRecord]): List[Long] =
    event.senderId ::
      usable.iterator
        .flatMap { r =>
          r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse(""))
        }
        .toList

  private def safeCharacterName(): String =
    scala.util.Try(JamConfig.config.name).getOrElse("")

  private def formatHistoryLines(
    collapsed: Seq[MessageRecord],
    usable: Seq[MessageRecord],
    selfId: Long,
    preferred: Map[Long, String],
  ): List[String] = {
    val nameOf =
      ChatFallbackService.senderNameResolver(usable, selfId, safeCharacterName(), preferred)
    val byMsgId =
      usable.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
    collapsed.reverseIterator
      .map { r =>
        val expandedMsg = ReplyExpand.expand(
          Option(r.message).getOrElse(""),
          id =>
            byMsgId.get(id).map { q =>
              val qWho = ChatPromptBuilder.speakerLabel(
                q.senderId,
                selfId,
                Option(q.senderName).getOrElse(""),
                preferred.getOrElse(q.senderId, ""),
              )
              ReplyExpand.formatQuote(qWho, Option(q.message).getOrElse(""))
            },
        )
        val shown = r.copy(message = ReplyExpand.expandMentions(expandedMsg, nameOf))
        ChatPromptBuilder.formatRecord(shown, selfId, preferredNamesByQQ = preferred)
      }
      .toList
  }

  def decide(
    event: ChatMessage,
    lull: Boolean,
    silenceHint: String = "",
    currentText: Option[String] = None,
    excludeMessageIds: Set[Long] = Set.empty,
    historyOverride: Option[Seq[MessageRecord]] = None,
    preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] = ids =>
      ChatFallbackService.preferredNamesByQQ(ids),
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  ): Task[Verdict] = {
    val c = cfg()
    val system =
      Option(c.replyJudgePrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val current = currentText.map(_.trim).filter(_.nonEmpty).getOrElse(Option(event.message).getOrElse(""))
    val drop = excludeMessageIds + event.messageId
    val fetchHistory =
      historyOverride match {
        case Some(h) => ZIO.succeed(h)
        case None =>
          JamContext.messagePool
            .lasts(event, 10, 1)
            .orLogDefault("回复判决读取近期消息失败", Seq.empty)
      }
    fetchHistory.flatMap { history =>
      val usable = ChatPromptBuilder.forPrompt(history.filterNot(record => drop.contains(record.messageId)))
      val collapsed = ChatPromptBuilder.collapseConsecutiveBotTurns(usable, event.selfId).take(8)
      preferredNamesLookup(collectNameIds(event, usable)).flatMap { preferred =>
        val nameOf =
          ChatFallbackService.senderNameResolver(usable, event.selfId, safeCharacterName(), preferred)
        val shownCurrent = ReplyExpand.expandMentions(current, nameOf)
        val lines = formatHistoryLines(collapsed, usable, event.selfId, preferred)
        val burst = if (lull) "" else burstLine(usable, event.selfId)
        val combinedHint = Seq(silenceHint, burst).map(_.trim).filter(_.nonEmpty).mkString("\n")
        val speaker = ChatPromptBuilder.speakerOf(event, event.selfId, preferred.getOrElse(event.senderId, ""))
        val user = buildUser(lines, shownCurrent, lull, combinedHint, speaker = speaker)
        client
          .completeAs("judge", system, user, maxTokensOverride = Some(32), webSearch = false)
          .flatMap { raw =>
            val parsed = parseDetailed(raw)
            val verdict = parsed.map(_._2).getOrElse(Verdict.Skip)
            val targetDesc = parsed.flatMap(_._1).getOrElse("未标")
            ZIO.logInfo(s"单线裁判结果：对象=$targetDesc -> $verdict").as(verdict)
          }
          .orLogDefault("回复判决调用失败", Verdict.Skip)
      }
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
  def parseLines(raw: String, candidateIds: List[String]): Map[String, LineAction] =
    parseLinesDetailed(raw, candidateIds).view.mapValues(_.action).toMap

  def parseLinesDetailed(raw: String, candidateIds: List[String]): Map[String, ParsedLineDecision] = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    if (trimmed.isEmpty || candidateIds.isEmpty) Map.empty
    else {
      val allowed = candidateIds.toSet
      val fromJson = parseJsonLines(trimmed, allowed)
      if (fromJson.nonEmpty) fromJson
      else {
        val fromText = scala.collection.mutable.Map.empty[String, ParsedLineDecision]
        trimmed.linesIterator.foreach { line =>
          line match {
            case LineVerdictRegex(rawId, rhs) =>
              val normId = normalizeLineId(rawId)
              if (allowed.contains(normId)) {
                val (targetOpt, actionPart) = splitTargetAndAction(rhs)
                parseSingleLineAction(actionPart).foreach { act =>
                  fromText.put(normId, ParsedLineDecision(act, targetOpt))
                }
              }
            case _ => ()
          }
        }
        if (fromText.nonEmpty) fromText.toMap
        else if (candidateIds.sizeIs == 1) {
          parseDetailed(trimmed) match {
            case Some((targetOpt, Verdict.Skip)) =>
              Map(candidateIds.head -> ParsedLineDecision(LineAction.Skip, targetOpt))
            case Some((targetOpt, Verdict.Deep)) =>
              Map(candidateIds.head -> ParsedLineDecision(LineAction.Deep(think = true), targetOpt))
            case Some((targetOpt, Verdict.Short)) =>
              Map(candidateIds.head -> ParsedLineDecision(LineAction.Deep(think = false), targetOpt))
            case None => Map.empty
          }
        } else Map.empty
      }
    }
  }

  private def normalizeLineId(rawId: String): String = {
    val up = Option(rawId).map(_.trim.toUpperCase).getOrElse("")
    if (up.startsWith("L")) up else s"L$up"
  }

  private def parseJsonLines(raw: String, allowed: Set[String]): Map[String, ParsedLineDecision] = {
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
          val targetOpt = (obj \ "target") match {
            case JString(s) => Option(s.trim).filter(_.nonEmpty)
            case _          => None
          }
          val thinkFlag = (obj \ "think") match {
            case JBool(b) => b
            case _        => false
          }
          for {
            id <- idOpt
            actionStr <- actionStrOpt
            (inlineTarget, cleanAction) = splitTargetAndAction(actionStr)
            action <- parseSingleLineAction(cleanAction, explicitThink = thinkFlag)
          } yield id -> ParsedLineDecision(action, targetOpt.orElse(inlineTarget))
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
           |对下面给出的每条候选线（L1、L2…），先判断最后这句话是对谁说的（对我/对某人/对大家），再逐行输出「L编号: 对象 | 动作」，动作只能是：不回、点一下、深追 或 深追(想)。全部不回也完全正常。""".stripMargin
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
       |请逐行输出每条线的判断（格式「L编号: 对象 | 动作」，对象写对我/对某人/对大家，动作可选：不回、点一下、深追、深追(想)）：""".stripMargin
  }

  def decideLines(
    event: ChatMessage,
    candidates: List[TopicLineGrouper.CandidateLine],
    silenceHint: String = "",
    excludeMessageIds: Set[Long] = Set.empty,
    historyOverride: Option[Seq[MessageRecord]] = None,
    preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] = ids =>
      ChatFallbackService.preferredNamesByQQ(ids),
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
        preferredNamesLookup(collectNameIds(event, usable)).flatMap { preferred =>
          val lines = formatHistoryLines(collapsed, usable, event.selfId, preferred)
          val burst = burstLine(usable, event.selfId)
          val combinedHint = Seq(silenceHint, burst).map(_.trim).filter(_.nonEmpty).mkString("\n")
          val user = buildLinesUser(lines, candidates, combinedHint)
          client
            .completeAs("judge_lines", system, user, maxTokensOverride = Some(128), webSearch = false)
            .flatMap { raw =>
              val detailed = parseLinesDetailed(raw, candidates.map(_.id))
              val summary =
                if (detailed.isEmpty) "无有效解析(全不回)"
                else
                  candidates
                    .flatMap(cand =>
                      detailed.get(cand.id).map { d =>
                        val targetDesc = d.target.getOrElse("未标")
                        s"${cand.id}($targetDesc->${d.action})"
                      },
                    )
                    .mkString("、")
              ZIO.logInfo(s"多线裁判结果：$summary").as(detailed.view.mapValues(_.action).toMap)
            }
            .orLogDefault("多线判决调用失败", Map.empty)
        }
      }
    }
  }
}
