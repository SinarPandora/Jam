package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord

/**
 * 发出前对比最近几句自己说过的话。太像就丢掉，不重新生成。
 */
object ReplyEcho {
  val Lookback: Int = 5

  def normalize(raw: String): String =
    Option(raw)
      .getOrElse("")
      .replaceAll("[\\s，。！？、,.!?;；:：~～…（）()\\[\\]【】\"“”'‘’]", "")

  def tooClose(candidate: String, recent: Seq[String]): Boolean = {
    val current = normalize(candidate)
    if (current.isEmpty) false
    else recent.iterator.map(normalize).filter(_.nonEmpty).exists(sameOrAlmost(current, _))
  }

  def sameOrAlmost(left: String, right: String): Boolean =
    if (left == right) true
    else {
      val (short, long) = if (left.length <= right.length) (left, right) else (right, left)
      short.nonEmpty && long.contains(short) && short.length.toDouble / long.length >= 0.8
    }

  /** 历史按新到旧。只取机器人自己的正文，跳过占位行。 */
  def recentOwn(history: Seq[MessageRecord], selfId: Long, limit: Int = Lookback): Seq[String] =
    history.iterator
      .filter(record => record.senderId == selfId && !ChatPromptBuilder.isPlaceholder(record))
      .map(record => Option(record.message).getOrElse(""))
      .filter(_.trim.nonEmpty)
      .take(math.max(0, limit))
      .toSeq
}
