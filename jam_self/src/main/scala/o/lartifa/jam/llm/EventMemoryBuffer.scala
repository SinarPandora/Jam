package o.lartifa.jam.llm

import scala.collection.mutable

/**
 * 会话事件记忆攒批：同会话攒满 N 条或超时后冲刷。
 */
final class EventMemoryBuffer {

  private final case class Bucket(
    lines: mutable.ListBuffer[String],
    firstAtMs: Long,
  )

  private val buckets: mutable.Map[String, Bucket] = mutable.Map.empty

  def observe(
    chatKey: String,
    line: String,
    batchSize: Int,
    batchMs: Long,
    nowMs: Long = System.currentTimeMillis(),
  ): Option[List[String]] = synchronized {
    val text = Option(line).map(_.trim).getOrElse("")
    val key = Option(chatKey).map(_.trim).getOrElse("")
    if (text.isEmpty || key.isEmpty || batchSize <= 0) None
    else {
      val clipped = text.take(240)
      val bucket = buckets.getOrElseUpdate(key, Bucket(mutable.ListBuffer.empty, nowMs))
      bucket.lines += clipped
      val dueByCount = bucket.lines.size >= batchSize
      val dueByTime = batchMs > 0 && (nowMs - bucket.firstAtMs) >= batchMs
      if (dueByCount || dueByTime) {
        val out = bucket.lines.toList
        buckets.remove(key)
        Some(out)
      } else None
    }
  }

  def pendingCount(chatKey: String): Int = synchronized {
    buckets.get(chatKey).map(_.lines.size).getOrElse(0)
  }

  def clear(): Unit = synchronized {
    buckets.clear()
  }
}
