package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileFactRecord

/**
 * 冷档案关键词唤醒：从正文抽实体词，与当前句/近窗匹配。
 */
object SocialColdMatcher {

  private val StopWords: Set[String] = Set(
    "的", "了", "吗", "呢", "啊", "吧", "呀", "哦", "哈", "呵",
    "是", "在", "有", "和", "与", "或", "及", "等", "就", "都",
    "很", "也", "还", "又", "被", "把", "给", "让", "对", "向",
    "这", "那", "这个", "那个", "什么", "怎么", "怎样", "为何",
    "一个", "一些", "一下", "一样", "可以", "不要", "没有", "不是",
    "自己", "我们", "你们", "他们", "她们", "大家", "别人",
    "今天", "昨天", "明天", "现在", "刚才", "以后", "之前",
    "喜欢", "讨厌", "感觉", "觉得", "知道", "记得", "想想",
    "养了", "有只", "有一", "一只", "真的", "好像", "可能", "应该",
    "以前", "一直", "比较", "非常", "特别", "经常", "偶尔", "有时候",
    "时候", "东西", "地方", "事情",
  )

  private val LatinToken = """(?iu)[a-z][a-z0-9_\-]{1,}""".r
  private val CjkChunk = """[\u4e00-\u9fff]{2,12}""".r
  private val DigitChunk = """\d{1,4}(?:岁|天|年)?""".r

  final case class Tokens(
    strong: List[String],
    cjkBigrams: List[String],
  )

  final case class WakeHit(
    fact: SocialProfileFactRecord,
    score: Int,
  )

  /** 从冷事实正文提取可匹配实体词（强专名 + 中文 2 字滑窗）。 */
  def extractTokens(content: String): List[String] = {
    val t = extractCategorized(content)
    (t.strong ++ t.cjkBigrams).distinct
  }

  private def extractCategorized(content: String): Tokens = {
    val text = Option(content).map(_.trim).getOrElse("")
    if (text.isEmpty) Tokens(Nil, Nil)
    else {
      val latin = LatinToken.findAllIn(text).map(_.toLowerCase).toList
      val digits = DigitChunk.findAllIn(text).toList
      val cjkRaw = CjkChunk.findAllIn(text).toList
      val cjkWholeAndTrigrams =
        cjkRaw.flatMap { chunk =>
          val trigrams =
            if (chunk.length >= 3) (0 to chunk.length - 3).map(i => chunk.substring(i, i + 3)).toList
            else Nil
          chunk :: trigrams
        }
      val cjkBigrams =
        cjkRaw
          .flatMap { chunk =>
            if (chunk.length >= 2) (0 to chunk.length - 2).map(i => chunk.substring(i, i + 2)).toList
            else Nil
          }
          .filterNot(StopWords.contains)
          .distinct
      val strong =
        (latin ++ digits ++ cjkWholeAndTrigrams)
          .map(_.trim)
          .filter(_.nonEmpty)
          .filterNot(t => StopWords.contains(t.toLowerCase))
          .distinct
      Tokens(strong = strong, cjkBigrams = cjkBigrams)
    }
  }

  /**
   * 在冷档案中匹配当前文本；按匹配度、confirm_count、最近确认时间排序，
   * 每人最多返回 maxPerPerson 条。
   * 仅命中单个普通 2 字中文滑窗不触发（除非该冷事实本身很短，避免误唤醒）。
   */
  def matchColdFacts(
    coldFactsByQQ: Map[Long, List[SocialProfileFactRecord]],
    queryTexts: Seq[String],
    maxPerPerson: Int = 2,
  ): Map[Long, List[SocialProfileFactRecord]] = {
    val haystack =
      queryTexts.iterator
        .map(Option(_).map(_.trim.toLowerCase).getOrElse(""))
        .filter(_.nonEmpty)
        .mkString("\n")
    if (haystack.isEmpty || coldFactsByQQ.isEmpty) Map.empty
    else {
      val limit = math.max(0, maxPerPerson)
      if (limit == 0) Map.empty
      else
        coldFactsByQQ.flatMap { case (qq, facts) =>
          val hits =
            facts.iterator
              .filter(f => SocialKinds.isCold(f.memoryTier))
              .flatMap { f =>
                val tokens = extractCategorized(f.content)
                val strongHits = tokens.strong.count(t => haystack.contains(t.toLowerCase))
                val bigramHits = tokens.cjkBigrams.count(t => haystack.contains(t))
                val matched =
                  if (strongHits > 0) strongHits * 2 + bigramHits
                  else if (bigramHits >= 2) bigramHits
                  else if (bigramHits == 1 && f.content.trim.length <= 4) 1
                  else 0
                if (matched <= 0) None
                else Some(WakeHit(f, matched))
              }
              .toList
              .sortBy { h =>
                val ts = Option(h.fact.lastConfirmedAt)
                val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
                val nano = ts.map(-_.getNano).getOrElse(0)
                (-h.score, -math.max(1, h.fact.confirmCount), sec, nano, -h.fact.id)
              }
              .take(limit)
              .map(_.fact)
          if (hits.isEmpty) None else Some(qq -> hits)
        }
    }
  }
}
