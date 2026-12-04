package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.JargonAutoLearn

import scala.util.matching.Regex

/**
 * 夜间低可信度提炼：从近期话题卡文本捞反复出现的短黑话。
 * 先规则扫「X就是Y」；再按短词出现次数达阈值收候选（释义暂空，落库时用占位）。
 */
object NetSenseNightlyExtractor {

  private val WordLike: Regex = """[\u4e00-\u9fffA-Za-z0-9_]{2,12}""".r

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

  /** 无模型时的规则兜底：教梗句 + 反复出现的短词。 */
  def extractRules(
    cards: Seq[ChatTopicCardRecord],
    minRepeat: Int,
    maxTerms: Int = 8,
  ): List[NetSenseDraft] = {
    val texts = cards.iterator.flatMap(c => List(c.title, c.summary)).map(Option(_).getOrElse("")).toList
    val taught =
      texts.flatMap(NetSenseFastDetector.extract).map { d =>
        d.copy(source = NetSenseSources.NightlyExtract)
      }
    val blob = texts.mkString("\n")
    val counts = scala.collection.mutable.Map.empty[String, Int]
    WordLike.findAllIn(blob).foreach { w =>
      val key = w.toLowerCase
      counts.update(key, counts.getOrElse(key, 0) + 1)
    }
    val stop = StopWords
    val repeated =
      counts.toList
        .filter { case (w, n) => n >= math.max(2, minRepeat) && !stop.contains(w) && w.length >= 2 }
        .sortBy { case (_, n) => -n }
        .take(math.max(0, maxTerms))
        .map { case (w, _) =>
          val original = WordLike.findAllIn(blob).find(_.equalsIgnoreCase(w)).getOrElse(w)
          NetSenseDraft(
            term = original,
            meaning = "群里反复提到，释义待补",
            source = NetSenseSources.NightlyExtract,
          )
        }
    (taught ++ repeated)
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
      if (term.isEmpty || meaning.isEmpty) None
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
        .map { learned =>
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

  private val StopWords: Set[String] = Set(
    "今天", "昨天", "明天", "大家", "我们", "你们", "他们", "这个", "那个", "什么",
    "怎么", "为什么", "可以", "不是", "就是", "还是", "然后", "因为", "所以", "一个",
    "没有", "已经", "真的", "感觉", "知道", "觉得", "一下", "时候", "东西", "问题",
    "the", "and", "for", "you", "are", "this", "that", "with", "have", "from",
  )
}
