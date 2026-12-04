package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.JargonAutoLearn

/**
 * 夜间低可信度提炼：从近期话题卡文本捞有明确释义的黑话。
 * 规则兜底只收「X就是Y」类教梗句，不写「释义待补」占位词。
 */
object NetSenseNightlyExtractor {

  final case class PromptPair(system: String, user: String)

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
      system =
        """你在整理群里反复出现的黑话/梗词。只输出 JSON 数组，每项含 term、meaning、aliases（可空数组）。
          |term 要短；meaning 一句话；不确定就低把握地写。不要解释，不要 markdown。""".stripMargin,
      user =
        s"""下面是近期话题卡摘要，请抽出本群可能在用的黑话（最多 8 条）：
           |$body
           |
           |示例：[{"term":"绝绝子","meaning":"特别好","aliases":[]}]""".stripMargin,
    )
  }

  /**
   * 无模型时的规则兜底：只收明确教梗句。
   * `minRepeat` 保留入参以兼容调用方，规则路径不再按词频写占位释义。
   */
  def extractRules(
    cards: Seq[ChatTopicCardRecord],
    minRepeat: Int,
    maxTerms: Int = 8,
  ): List[NetSenseDraft] = {
    val _ = minRepeat
    val texts = cards.iterator.flatMap(c => List(c.title, c.summary)).map(Option(_).getOrElse("")).toList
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
  }

  def parseDrafts(raw: String, confidence: Int): List[NetSenseDraft] = {
    val text = Option(raw).getOrElse("")
    val conf = NetSenseConfidence.clamp(confidence)
    // 尽量从 JSON 数组里抠对象；失败则回落规则教梗句
    val fromJson = parseJsonArray(text).flatMap { obj =>
      val term = field(obj, "term").orElse(field(obj, "词")).getOrElse("").trim.take(80)
      val meaning = field(obj, "meaning").orElse(field(obj, "释义")).getOrElse("").trim.take(200)
      if (term.isEmpty || !NetSenseMeaning.isUsable(meaning)) None
      else {
        val aliases = fieldArray(obj, "aliases").getOrElse(Nil)
        Some(
          NetSenseDraft(
            term = term,
            meaning = meaning,
            aliases = aliases,
            source = NetSenseSources.NightlyExtract,
            confidence = conf,
          ),
        )
      }
    }
    if (fromJson.nonEmpty) fromJson
    else
      text.linesIterator.toList
        .flatMap(line => JargonAutoLearn.extract(line))
        .collect {
          case learned if NetSenseMeaning.isUsable(learned.meaning) =>
            NetSenseDraft(
              term = learned.term,
              meaning = learned.meaning,
              source = NetSenseSources.NightlyExtract,
              confidence = conf,
            )
        }
  }

  private def parseJsonArray(raw: String): List[String] = {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    if (start < 0 || end <= start) Nil
    else {
      val inner = raw.substring(start + 1, end)
      val objs = scala.collection.mutable.ListBuffer.empty[String]
      var depth = 0
      val buf = new StringBuilder
      var i = 0
      while (i < inner.length) {
        val ch = inner.charAt(i)
        if (ch == '{') {
          if (depth == 0) buf.clear()
          depth += 1
          buf.append(ch)
        } else if (ch == '}') {
          buf.append(ch)
          depth -= 1
          if (depth == 0) objs += buf.toString()
        } else if (depth > 0) buf.append(ch)
        i += 1
      }
      objs.toList
    }
  }

  private def field(obj: String, key: String): Option[String] = {
    val re = (""""%s"\s*:\s*"([^"]*)"""".format(java.util.regex.Pattern.quote(key))).r
    re.findFirstMatchIn(obj).map(_.group(1))
  }

  private def fieldArray(obj: String, key: String): Option[List[String]] = {
    val re = (""""%s"\s*:\s*\[(.*?)\]""".format(java.util.regex.Pattern.quote(key))).r
    re.findFirstMatchIn(obj).map { m =>
      val inner = m.group(1)
      """"([^"]*)"""".r.findAllMatchIn(inner).map(_.group(1).trim).filter(_.nonEmpty).toList
    }
  }

}
