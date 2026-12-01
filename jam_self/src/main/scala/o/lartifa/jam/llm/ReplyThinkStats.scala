package o.lartifa.jam.llm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 认真思考发出次数与冷却时间：内存计数，重启清零。
 * 一次「想」只要至少发出一条，本会话和启动后总数各加一，并刷新本会话冷却时间。
 */
object ReplyThinkStats {
  private val total = new AtomicLong(0L)
  private val perChat = new ConcurrentHashMap[String, AtomicLong]()
  private val lastSentMs = new ConcurrentHashMap[String, Long]()

  def recordSent(chatKey: String, nowMs: Long = System.currentTimeMillis()): Unit = {
    total.incrementAndGet()
    perChat.computeIfAbsent(chatKey, _ => new AtomicLong(0L)).incrementAndGet()
    lastSentMs.put(chatKey, nowMs)
    ()
  }

  def totalSent: Long = total.get()

  def sessionSent(chatKey: String): Long =
    Option(perChat.get(chatKey)).map(_.get()).getOrElse(0L)

  def lastSentAt(chatKey: String): Long =
    Option(lastSentMs.get(chatKey)).getOrElse(0L)

  /** 同会话刚认真思考回过一次且未过冷却窗时返回 true；cooldownMs <= 0 关闭。 */
  def inCooldown(
    chatKey: String,
    cooldownMs: Long,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean = {
    val last = lastSentAt(chatKey)
    cooldownMs > 0L && last > 0L && nowMs >= last && (nowMs - last) < cooldownMs
  }
}
