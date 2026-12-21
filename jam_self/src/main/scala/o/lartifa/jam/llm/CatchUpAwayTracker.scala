package o.lartifa.jam.llm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 按群记住离开：忙碌且未叫醒，或整机睡眠。叫醒窗暂停计时但不触发补看。
 * 回到普通格或起床后，若离开已满 15 分钟，交出这次离开的起点。
 */
final class CatchUpAwayTracker {

  private final class Slot {
    var awayStartedAtMs: Long = 0L
    var paused: Boolean = false
  }

  private val slots = new ConcurrentHashMap[String, Slot]()
  private val sleeping = new AtomicBoolean(false)
  private val sleepStartedAtMs = new AtomicLong(0L)

  def isSleeping: Boolean = sleeping.get()

  def markSleepStart(nowMs: Long): Unit = {
    sleeping.set(true)
    sleepStartedAtMs.set(nowMs)
  }

  def sleepAwayMs(nowMs: Long): Long = {
    val start = sleepStartedAtMs.get()
    if (start <= 0L) 0L else math.max(0L, nowMs - start)
  }

  def markSleepEnd(): Unit = {
    sleeping.set(false)
    sleepStartedAtMs.set(0L)
    slots.clear()
  }

  /**
   * @param periodLooking 当前是否处于普通格（不含叫醒窗）
   * @param wakePaused 忙碌中但叫醒窗仍有效
   * @return 回到看群且离开已满 15 分钟时，给出离开起点
   */
  def observe(
    chatKey: String,
    periodLooking: Boolean,
    wakePaused: Boolean,
    nowMs: Long,
  ): Option[Long] = {
    if (sleeping.get()) {
      markAway(chatKey, nowMs)
      None
    } else if (periodLooking) {
      takeIfLongEnough(chatKey, nowMs)
    } else if (wakePaused) {
      pause(chatKey)
      None
    } else {
      markAway(chatKey, nowMs)
      None
    }
  }

  def forceCatchUpIfLongEnough(chatKey: String, awayStartedAtMs: Long, nowMs: Long): Option[Long] = {
    val _ = chatKey
    if (awayStartedAtMs > 0L && CatchUpUnreadLogic.longEnough(nowMs - awayStartedAtMs))
      Some(awayStartedAtMs)
    else None
  }

  private def slotFor(chatKey: String): Slot =
    slots.computeIfAbsent(chatKey, _ => new Slot)

  private def markAway(chatKey: String, nowMs: Long): Unit = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      if (slot.awayStartedAtMs <= 0L) slot.awayStartedAtMs = nowMs
      slot.paused = false
    }
  }

  private def pause(chatKey: String): Unit = {
    val slot = slotFor(chatKey)
    slot.synchronized {
      slot.paused = true
    }
  }

  private def takeIfLongEnough(chatKey: String, nowMs: Long): Option[Long] = {
    val slot = slots.get(chatKey)
    if (slot == null) None
    else
      slot.synchronized {
        val start = slot.awayStartedAtMs
        slot.awayStartedAtMs = 0L
        slot.paused = false
        if (start > 0L && CatchUpUnreadLogic.longEnough(nowMs - start)) Some(start)
        else None
      }
  }
}

object CatchUpAwayTracker {
  lazy val shared: CatchUpAwayTracker = new CatchUpAwayTracker
}
