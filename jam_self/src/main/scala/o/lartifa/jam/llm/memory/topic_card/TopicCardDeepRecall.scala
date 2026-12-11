package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord

/**
 * 高相关旧话题卡穿透近景闲置硬切：从向量候选里挑出近景未收录、且相似度够高的历史卡。
 */
object TopicCardDeepRecall {

  def select(
    candidates: Seq[(ChatTopicCardRecord, Double)],
    near: Seq[ChatTopicCardRecord],
    minScore: Double,
    maxCards: Int,
  ): Seq[ChatTopicCardRecord] = {
    val limit = math.max(0, maxCards)
    if (limit == 0 || minScore <= 0.0 || minScore >= 1.0) Nil
    else {
      val nearIds = near.map(_.id).toSet
      candidates
        .iterator
        .filter { case (card, sim) => sim >= minScore && !nearIds.contains(card.id) }
        .toSeq
        .sortBy { case (_, sim) => -sim }
        .take(limit)
        .map(_._1)
    }
  }
}
