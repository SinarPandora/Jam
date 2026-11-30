package o.lartifa.jam.llm

import scala.collection.mutable

/**
 * 人物记忆攒批：同发送者攒满 N 条或超时后冲刷一次。
 * 纯内存、无副作用，方便单测。
 */
final class PersonMemoryBuffer {

  private final case class Bucket(
    lines: mutable.ListBuffer[String],
    firstAtMs: Long,
  )

  private val buckets: mutable.Map[Long, Bucket] = mutable.Map.empty

  /**
   * @return 若应冲刷，返回待写入的片段并清空该桶；否则 None
   */
  def observe(
    senderId: Long,
    line: String,
    batchSize: Int,
    batchMs: Long,
    nowMs: Long = System.currentTimeMillis(),
  ): Option[List[String]] = synchronized {
    val text = Option(line).map(_.trim).getOrElse("")
    if (text.isEmpty || batchSize <= 0) None
    else {
      val clipped = text.take(240)
      val bucket = buckets.getOrElseUpdate(senderId, Bucket(mutable.ListBuffer.empty, nowMs))
      bucket.lines += clipped
      val dueByCount = bucket.lines.size >= batchSize
      val dueByTime = batchMs > 0 && (nowMs - bucket.firstAtMs) >= batchMs
      if (dueByCount || dueByTime) {
        val out = bucket.lines.toList
        buckets.remove(senderId)
        Some(out)
      } else None
    }
  }

  /** 测试 / 运维：当前桶大小 */
  def pendingCount(senderId: Long): Int = synchronized {
    buckets.get(senderId).map(_.lines.size).getOrElse(0)
  }

  def clear(): Unit = synchronized {
    buckets.clear()
  }
}
