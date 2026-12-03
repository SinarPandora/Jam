package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.database.BotPreferenceRecord

/**
 * 零 API 延迟喜好匹配：先关键词，再用现成话题向量做余弦点积。
 */
object PreferenceMatcher {

  final case class CachedPreference(
    record: BotPreferenceRecord,
    keywords: List[String],
    embedding: Option[Array[Float]],
  )

  def matchText(
    text: String,
    cache: Seq[CachedPreference],
    topicEmbedding: Option[Array[Float]] = None,
    minSemanticScore: Double = 0.55,
    limit: Int = 2,
  ): List[PreferenceMatch] = {
    val n = math.max(0, limit)
    if (n == 0 || cache.isEmpty) Nil
    else {
      val hay = Option(text).getOrElse("").toLowerCase
      val byKeyword =
        cache.iterator.flatMap { c =>
          val hit =
            c.keywords.exists(k => k.length >= 2 && hay.contains(k.toLowerCase)) ||
              (c.record.topic.length >= 2 && hay.contains(c.record.topic.toLowerCase))
          if (hit) Some(PreferenceMatch(c.record, 1.0, byKeyword = true)) else None
        }.toList

      val semantic =
        if (byKeyword.nonEmpty || topicEmbedding.isEmpty) Nil
        else {
          val query = topicEmbedding.get
          cache.iterator.flatMap { c =>
            c.embedding.flatMap { emb =>
              val score = cosine(query, emb)
              if (score >= minSemanticScore)
                Some(PreferenceMatch(c.record, score, byKeyword = false))
              else None
            }
          }.toList
        }

      (byKeyword ++ semantic)
        .groupBy(_.record.id)
        .values
        .map(_.maxBy(_.score))
        .toList
        .sortBy(m => (-m.score, m.record.id))
        .take(n)
    }
  }

  private[preference] def cosine(a: Array[Float], b: Array[Float]): Double = {
    val n = math.min(a.length, b.length)
    if (n <= 0) 0.0
    else {
      var dot = 0.0
      var na = 0.0
      var nb = 0.0
      var i = 0
      while (i < n) {
        val x = a(i).toDouble
        val y = b(i).toDouble
        dot += x * y
        na += x * x
        nb += y * y
        i += 1
      }
      if (na <= 0 || nb <= 0) 0.0
      else dot / (math.sqrt(na) * math.sqrt(nb))
    }
  }
}
