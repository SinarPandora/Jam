package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord}

import java.time.LocalDateTime

/**
 * 近窗 / 话题卡近景闲置硬切：只挡开口注入，不删库。
 * 计时锚点：上一句人类消息；话题卡按 `last_active_at`。
 */
object NearIdleCut {

  def cutoff(now: LocalDateTime, nearIdleHours: Int): Option[LocalDateTime] =
    if (nearIdleHours <= 0) None
    else Some(now.minusHours(nearIdleHours.toLong))

  /** 去掉 `last_active_at` 早于阈值的卡；`nearIdleHours ≤ 0` 原样返回。 */
  def keepCards(
    cards: Seq[ChatTopicCardRecord],
    now: LocalDateTime,
    nearIdleHours: Int,
  ): Seq[ChatTopicCardRecord] =
    cutoff(now, nearIdleHours) match {
      case None      => cards
      case Some(cut) => cards.filter(c => !c.lastActiveAt.isBefore(cut))
    }

  /**
   * 对话近窗：上一句人类消息已过期则清空；否则只留阈值内原文。
   * `historyNewestFirst` 不含本轮（本轮由调用方另拼）。
   */
  def keepMessages(
    historyNewestFirst: Seq[MessageRecord],
    selfId: Long,
    now: LocalDateTime,
    nearIdleHours: Int,
  ): Seq[MessageRecord] =
    cutoff(now, nearIdleHours) match {
      case None => historyNewestFirst
      case Some(cut) =>
        val lastHuman = historyNewestFirst.find(r => r.senderId != selfId)
        lastHuman match {
          case Some(h) if h.timestamp.isBefore(cut) => Nil
          case _ => historyNewestFirst.filter(r => !r.timestamp.isBefore(cut))
        }
    }
}
