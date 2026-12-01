package o.lartifa.jam.llm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 认真思考发出次数：内存计数，重启清零。
 * 一次「想」只要至少发出一条，本会话和启动后总数各加一。
 */
object ReplyThinkStats {
  private val total = new AtomicLong(0L)
  private val perChat = new ConcurrentHashMap[String, AtomicLong]()

  def recordSent(chatKey: String): Unit = {
    total.incrementAndGet()
    perChat.computeIfAbsent(chatKey, _ => new AtomicLong(0L)).incrementAndGet()
    ()
  }

  def totalSent: Long = total.get()

  def sessionSent(chatKey: String): Long =
    Option(perChat.get(chatKey)).map(_.get()).getOrElse(0L)
}
