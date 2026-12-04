package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord}
import o.lartifa.jam.llm.{ChatPromptBuilder, JargonAutoLearn, ReplyBubbles}
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JObject, JString, JValue}

/**
 * 网感词条抽取：
 * - 快车道：单句/同人近邻长段教梗即时抽结构化词条（由来、用法、关联触发词）
 * - 夜间慢车道：按近期话题卡时间窗读真实对话原文抽梗（降级或无密钥时仍可只用规则收明确教梗句）
 */
object NetSenseNightlyExtractor {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  final case class PromptPair(system: String, user: String)

  private val SystemPrompt: String =
    """你在整理群聊里的黑话、热梗与群内典故。只输出一个 JSON 数组，不要解释，不要 markdown。
      |每项字段：
      |- term：短梗词（必填，≤20字）
      |- meaning：清楚写出意思与由来/典故（必填，一两句话，≤300字；没把握不要编）
      |- aliases：同义词/常见简称数组（可空，仅同义替代，不要塞关联梗）
      |- usage_hint：什么时候用、怎么用、或一句例句（可空字符串，≤120字）
      |- related_terms：常连用的关联梗或高辨识度触发词数组（如常搭配的词/原错字来源；不要放「可以/提到/时候」这类泛词）
      |规则：
      |- 只有发言里明确解释了意思或用法才收；只是提问「这是什么梗」、打招呼或普通闲聊，必须输出 []
      |- 不要编造未在原文出现过的由来或关联""".stripMargin

  def buildFastPrompt(
    speakerName: String,
    neighborLines: Seq[String],
    currentText: String,
  ): PromptPair = {
    val who = Option(speakerName).map(_.trim).filter(_.nonEmpty).getOrElse("群友")
    val lines =
      (neighborLines.map(_.trim).filter(_.nonEmpty) :+ Option(currentText).map(_.trim).getOrElse(""))
        .filter(_.nonEmpty)
        .map(t => s"$who：$t")
        .mkString("\n")
    PromptPair(
      system = SystemPrompt,
      user =
        s"""下面是一位群友刚发的教梗/科普发言（若有多行则是他紧邻连续发的）：
           |$lines
           |
           |请抽成 JSON 数组（没有明确教梗就返回 []）。
           |示例：[{"term":"极速暗器","meaning":"指打计算器拼音 jisuanqi 时被拆成 ji su an qi 打出的错字梗","aliases":[],"usage_hint":"打字笔误时自嘲或调侃，如：在内部火影通道使用极速暗器","related_terms":["内部火影通道","计算器","jisuanqi"]}]""".stripMargin,
    )
  }

  def buildConversationPrompt(
    dialogueLines: Seq[String],
    cards: Seq[ChatTopicCardRecord],
  ): PromptPair = {
    val cardHints =
      if (cards.isEmpty) ""
      else {
        val titles = cards.take(8).map(c => Option(c.title).map(_.trim).getOrElse("")).filter(_.nonEmpty)
        if (titles.isEmpty) "" else s"近期话题背景：${titles.mkString("、")}\n\n"
      }
    val body = dialogueLines.mkString("\n")
    PromptPair(
      system = SystemPrompt,
      user =
        s"""${cardHints}下面是近期真实聊天记录，请从中抽出有明确解释或约定用法的群黑话/热梗（最多 8 条，没有就返回 []）：
           |$body""".stripMargin,
    )
  }

  /** 对话原文不可用时的话题卡摘要回退。 */
  def buildPrompt(cards: Seq[ChatTopicCardRecord]): PromptPair = {
    val body =
      cards
        .take(24)
        .map { c =>
          val title = Option(c.title).map(_.trim).getOrElse("")
          val summary = Option(c.summary).map(_.trim).getOrElse("")
          s"- $title：$summary"
        }
        .mkString("\n")
    PromptPair(
      system = SystemPrompt,
      user =
        s"""下面是近期话题卡摘要，请抽出本群有明确释义的黑话（最多 8 条，没有就返回 []）：
           |$body""".stripMargin,
    )
  }

  /**
   * 无模型时的规则兜底（对话原文）：只收明确教梗句，不写占位释义。
   */
  def extractRulesFromMessages(
    messages: Seq[MessageRecord],
    maxTerms: Int = 8,
  ): List[NetSenseDraft] = {
    val texts =
      ChatPromptBuilder
        .forPrompt(messages)
        .iterator
        .map(r => Option(r.message).getOrElse(""))
        .toList
    extractTaughtOnly(texts, maxTerms)
  }

  /**
   * 无模型时的规则兜底（话题卡）：只收明确教梗句，不写「释义待补」占位词。
   * `minRepeat` 保留入参以兼容调用方。
   */
  def extractRules(
    cards: Seq[ChatTopicCardRecord],
    minRepeat: Int,
    maxTerms: Int = 8,
  ): List[NetSenseDraft] = {
    val _ = minRepeat
    val texts = cards.iterator.flatMap(c => List(c.title, c.summary)).map(Option(_).getOrElse("")).toList
    extractTaughtOnly(texts, maxTerms)
  }

  private def extractTaughtOnly(texts: List[String], maxTerms: Int): List[NetSenseDraft] =
    texts
      .flatMap(NetSenseFastDetector.extract)
      .map(_.copy(source = NetSenseSources.NightlyExtract))
      .filter(d => NetSenseMeaning.isUsable(d.meaning))
      .groupBy(_.term.trim.toLowerCase)
      .values
      .iterator
      .map(_.head)
      .take(math.max(0, maxTerms))
      .toList

  def parseDrafts(
    raw: String,
    confidence: Int,
    source: String = NetSenseSources.NightlyExtract,
  ): List[NetSenseDraft] =
    parseDraftsStrict(raw, confidence, source).getOrElse {
      val text = Option(raw).getOrElse("")
      val conf = NetSenseConfidence.clamp(confidence)
      text.linesIterator.toList
        .flatMap(line => JargonAutoLearn.extract(line))
        .collect {
          case learned if NetSenseMeaning.isUsable(learned.meaning) =>
            NetSenseDraft(
              term = learned.term,
              meaning = learned.meaning,
              source = source,
              confidence = conf,
            )
        }
    }

  /**
   * 区分「模型明确判无需入库返回 `[]`（Some(Nil)）」与「输出不可解析（None）」。
   */
  def parseDraftsStrict(
    raw: String,
    confidence: Int,
    source: String = NetSenseSources.NightlyExtract,
  ): Option[List[NetSenseDraft]] = {
    val cleaned = stripJson(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    if (cleaned.isEmpty) None
    else {
      val parsedOpt: Option[JValue] =
        try Some(parse(cleaned))
        catch {
          case _: Throwable =>
            extractArray(cleaned).flatMap { arr =>
              try Some(parse(arr))
              catch { case _: Throwable => None }
            }
        }
      val conf = NetSenseConfidence.clamp(confidence)
      parsedOpt.flatMap {
        case JArray(Nil) => Some(Nil)
        case JArray(arr) => Some(arr.flatMap(parseOne(_, conf, source)).take(8))
        case obj: JObject => Some(parseOne(obj, conf, source).toList)
        case _ => None
      }
    }
  }

  private def parseOne(v: JValue, conf: Int, source: String): Option[NetSenseDraft] = {
    val obj = v match {
      case o: JObject => o.obj.toMap
      case _          => return None
    }
    def str(keys: String*): String =
      keys.iterator
        .flatMap(obj.get)
        .collectFirst {
          case JString(s) => s.trim
          case other if other.values != null => other.values.toString.trim
        }
        .getOrElse("")
    def strList(keys: String*): List[String] =
      keys.iterator
        .flatMap(obj.get)
        .collectFirst {
          case JArray(items) =>
            items.collect { case JString(s) => s.trim }.filter(_.nonEmpty).distinct
          case JString(s) if s.trim.nonEmpty =>
            s.split("[,，、/\\n]+").map(_.trim).filter(_.nonEmpty).distinct.toList
        }
        .getOrElse(Nil)

    val term = str("term", "词").take(80)
    val meaning = str("meaning", "释义").take(600)
    if (term.isEmpty || !NetSenseMeaning.isUsable(meaning)) None
    else {
      val aliases = strList("aliases", "别名")
      val usageHint = str("usage_hint", "usage", "用法").take(240)
      val related = strList("related_terms", "related", "关联词", "关联")
      Some(
        NetSenseDraft(
          term = term,
          meaning = meaning,
          aliases = aliases,
          usageHint = usageHint,
          relatedTerms = related,
          source = source,
          confidence = conf,
        ),
      )
    }
  }

  private def stripJson(raw: String): String = {
    val t = raw.trim
    if (t.startsWith("```")) {
      val body = t.stripPrefix("```json").stripPrefix("```JSON").stripPrefix("```").trim
      val end = body.lastIndexOf("```")
      if (end >= 0) body.substring(0, end).trim else body
    } else t
  }

  private def extractArray(raw: String): Option[String] = {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    if (start >= 0 && end > start) Some(raw.substring(start, end + 1)) else None
  }
}
