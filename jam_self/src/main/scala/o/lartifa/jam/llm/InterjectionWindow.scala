package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.ChatMessage

import java.util.concurrent.ConcurrentHashMap

/**
 * 群级普通闲聊的未判消息窗口：
 * 保留每个人发过的内容，不再因为别人接着说话就把前人的话直接丢掉；
 * 同时通过首条消息起算的最大等待上限与积压条数阈值，防止热闹群一直把裁判往后推。
 */
final class InterjectionWindow {

  private final class ChatSlot {
    var pending: Vector[InterjectionWindow.PendingEntry] = Vector.empty
    var firstPendingAtMs: Long = 0L
    var lastMessageAtMs: Long = 0L
    var lastSenderId: Long = 0L
    var lastEvaluatedMsgId: Long = 0L
  }

  private val slots = new ConcurrentHashMap[String, ChatSlot]()

  private def slotFor(chatKey: String): ChatSlot =
    slots.computeIfAbsent(chatKey, _ => new ChatSlot())

  /** 记录一条待判人类消息，并返回记录前的最后说话人及更新后快照。 */
  def recordPending(
    chatKey: String,
    entry: InterjectionWindow.PendingEntry,
    maxRetain: Int = 20,
    maxAgeMs: Long = 180_000L,
  ): (Boolean, InterjectionWindow.WindowSnapshot) = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      val wasSameSender =
        slot.pending.nonEmpty && slot.lastSenderId > 0L && slot.lastSenderId == entry.senderId
      val fresh =
        if (maxAgeMs > 0L)
          slot.pending.filter(p => entry.timestampMs - p.timestampMs <= maxAgeMs)
        else slot.pending
      val withoutDup =
        if (entry.messageId > 0L) fresh.filterNot(_.messageId == entry.messageId)
        else fresh
      val appended = (withoutDup :+ entry).takeRight(math.max(1, maxRetain))
      slot.pending = appended
      slot.firstPendingAtMs = appended.headOption.map(_.timestampMs).getOrElse(0L)
      slot.lastMessageAtMs = entry.timestampMs
      slot.lastSenderId = entry.senderId
      val snap = InterjectionWindow.WindowSnapshot(
        pending = slot.pending,
        firstPendingAtMs = slot.firstPendingAtMs,
        lastMessageAtMs = slot.lastMessageAtMs,
        lastEvaluatedMsgId = slot.lastEvaluatedMsgId,
      )
      (wasSameSender, snap)
    }
  }

  def snapshot(chatKey: String): InterjectionWindow.WindowSnapshot = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      InterjectionWindow.WindowSnapshot(
        pending = slot.pending,
        firstPendingAtMs = slot.firstPendingAtMs,
        lastMessageAtMs = slot.lastMessageAtMs,
        lastEvaluatedMsgId = slot.lastEvaluatedMsgId,
      )
    }
  }

  /** 标记本轮裁判或机器人发言已处理到指定消息，清掉已覆盖的待判条目。 */
  def markHandledUpTo(chatKey: String, upToMessageId: Long, upToTimestampMs: Long): Unit = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      val remaining =
        if (upToMessageId > 0L)
          slot.pending.filter(p => p.messageId > upToMessageId)
        else
          slot.pending.filter(p => p.timestampMs > upToTimestampMs)
      slot.pending = remaining
      slot.firstPendingAtMs = remaining.headOption.map(_.timestampMs).getOrElse(0L)
      if (remaining.isEmpty) {
        slot.lastMessageAtMs = 0L
        slot.lastSenderId = 0L
      }
      if (upToMessageId > slot.lastEvaluatedMsgId) {
        slot.lastEvaluatedMsgId = upToMessageId
      }
    }
  }

  def clear(chatKey: String): Unit = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      slot.pending = Vector.empty
      slot.firstPendingAtMs = 0L
      slot.lastMessageAtMs = 0L
      slot.lastSenderId = 0L
    }
  }
}

object InterjectionWindow {

  final case class PendingEntry(
    messageId: Long,
    senderId: Long,
    senderName: String,
    rawText: String,
    expandedText: String,
    timestampMs: Long,
    event: ChatMessage,
  )

  final case class WindowSnapshot(
    pending: Vector[PendingEntry],
    firstPendingAtMs: Long,
    lastMessageAtMs: Long,
    lastEvaluatedMsgId: Long,
  )

  /**
   * 计算本次群级多线裁判还需要等待多久（毫秒）：
   * - 若个人连发与防抖均关闭（<= 0），直接 0ms 触发；
   * - 若未判消息达到上限条数，或自首条未判消息起算已达最大等待上限，直接 0ms 触发，不再往后推；
   * - 否则按常规防抖 / 同人连发等待，并与剩余最大等待时间取较小值。
   */
  def computeDelayMs(
    snap: WindowSnapshot,
    isContinuingSameSender: Boolean,
    burstMs: Long,
    burstContinueMs: Long,
    debounceMs: Long,
    maxWaitMs: Long,
    maxPendingMsgs: Int,
    nowMs: Long,
  ): Long = {
    if (burstMs <= 0L && debounceMs <= 0L) 0L
    else if (maxPendingMsgs > 0 && snap.pending.sizeIs >= maxPendingMsgs) 0L
    else {
      val start = if (snap.firstPendingAtMs > 0L) snap.firstPendingAtMs else nowMs
      val elapsed = math.max(0L, nowMs - start)
      if (maxWaitMs > 0L && elapsed >= maxWaitMs) 0L
      else {
        val baseWait =
          if (isContinuingSameSender) math.max(debounceMs, burstContinueMs)
          else math.max(0L, debounceMs)
        if (maxWaitMs > 0L) math.min(baseWait, math.max(0L, maxWaitMs - elapsed))
        else baseWait
      }
    }
  }
}
