package o.lartifa.jam.llm.gate

import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.llm.gate.ActivityCalendarLogic.{CalendarMode, Period, TimeRange}

import java.time.{Instant, LocalDate, ZoneId}
import scala.util.Random

/**
 * 全局钟点段内按额度切忙碌格。同一天、同一配置，排法固定。
 * 钟点段外或未配置 → 活跃。重叠分钟只要有一段当前格忙碌，就算忙碌。
 */
object BusyPeriodLogic {

  final case class Slot(offsetMinutes: Int, lengthMinutes: Int)

  def periodAt(
    settings: BusyPeriodSettings,
    nowMs: Long,
    zone: ZoneId = ActivityCalendarLogic.DefaultZone,
  ): Period = {
    if (!settings.enabled) Period.Active
    else {
      val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
      val minute = zdt.getHour * 60 + zdt.getMinute
      val localDate = zdt.toLocalDate
      val hits = settings.windows.filter { range =>
        range.contains(minute) && settings.days.contains(occurrenceDate(range, localDate, minute).getDayOfWeek)
      }
      if (hits.isEmpty) Period.Active
      else if (hits.exists(windowBusy(_, settings, localDate, minute))) Period.Busy
      else Period.Active
    }
  }

  /** 给现有忙碌门禁用：忙碌 → 全天 BusyIn；否则 Unset（全活跃）。 */
  def modeAt(
    settings: BusyPeriodSettings,
    nowMs: Long,
    zone: ZoneId = ActivityCalendarLogic.DefaultZone,
  ): CalendarMode =
    periodAt(settings, nowMs, zone) match {
      case Period.Busy   => CalendarMode.BusyIn(List(TimeRange(0, 24 * 60)))
      case Period.Active => CalendarMode.Unset
    }

  def windowDurationMinutes(range: TimeRange): Int =
    if (range.startMinute == range.endMinute) 0
    else if (range.startMinute < range.endMinute) range.endMinute - range.startMinute
    else (24 * 60 - range.startMinute) + range.endMinute

  def slotsFor(range: TimeRange, periodMinutes: Int): Vector[Slot] = {
    val duration = windowDurationMinutes(range)
    val step = math.max(1, periodMinutes)
    val buf = Vector.newBuilder[Slot]
    var offset = 0
    while (offset < duration) {
      val len = math.min(step, duration - offset)
      buf += Slot(offset, len)
      offset += step
    }
    buf.result()
  }

  def busyMinutes(
    range: TimeRange,
    settings: BusyPeriodSettings,
    occurrenceDate: LocalDate,
  ): Int = {
    val slots = slotsFor(range, settings.periodMinutes)
    val chosen = chooseBusySlots(slots, windowDurationMinutes(range) * settings.busyRatio, seedOf(occurrenceDate, range))
    chosen.iterator.map(slots(_).lengthMinutes).sum
  }

  def occurrenceDate(range: TimeRange, localDate: LocalDate, minuteOfDay: Int): LocalDate =
    if (range.startMinute < range.endMinute) localDate
    else if (minuteOfDay >= range.startMinute) localDate
    else localDate.minusDays(1)

  private def windowBusy(
    range: TimeRange,
    settings: BusyPeriodSettings,
    localDate: LocalDate,
    minuteOfDay: Int,
  ): Boolean = {
    val startDate = occurrenceDate(range, localDate, minuteOfDay)
    val offset = minuteOffset(range, minuteOfDay)
    val slots = slotsFor(range, settings.periodMinutes)
    val chosen = chooseBusySlots(
      slots,
      windowDurationMinutes(range) * settings.busyRatio,
      seedOf(startDate, range),
    )
    slots.zipWithIndex.exists { case (slot, idx) =>
      chosen.contains(idx) && offset >= slot.offsetMinutes && offset < slot.offsetMinutes + slot.lengthMinutes
    }
  }

  private def minuteOffset(range: TimeRange, minuteOfDay: Int): Int =
    if (minuteOfDay >= range.startMinute) minuteOfDay - range.startMinute
    else minuteOfDay + (24 * 60 - range.startMinute)

  private def seedOf(date: LocalDate, range: TimeRange): Long =
    date.toEpochDay * 1_000_003L + range.startMinute * 1_009L + range.endMinute

  private[gate] def chooseBusySlots(slots: Vector[Slot], targetBusy: Double, seed: Long): Set[Int] = {
    if (slots.isEmpty || targetBusy <= 0.0) Set.empty
    else {
      val total = slots.map(_.lengthMinutes).sum
      if (targetBusy >= total) slots.indices.toSet
      else {
        val chosen = pickClosestSlots(slots, targetBusy, seed)
        clusterSameLength(slots, chosen)
      }
    }
  }

  /**
   * 按种子顺序挑格：加上这一格能更接近目标就留下。
   * 再尝试换一格，让总忙碌分钟更贴近目标。
   */
  private def pickClosestSlots(slots: Vector[Slot], targetBusy: Double, seed: Long): Set[Int] = {
    val order = Random(seed).shuffle(slots.indices.toList)
    val chosen = scala.collection.mutable.Set.empty[Int]
    var sum = 0
    order.foreach { idx =>
      val next = sum + slots(idx).lengthMinutes
      val better =
        math.abs(next.toDouble - targetBusy) < math.abs(sum.toDouble - targetBusy) ||
          (math.abs(next.toDouble - targetBusy) == math.abs(sum.toDouble - targetBusy) && next <= targetBusy)
      if (better) {
        chosen += idx
        sum = next
      }
    }
    improveBySwap(slots, chosen.toSet, targetBusy)
  }

  private def improveBySwap(slots: Vector[Slot], chosen: Set[Int], targetBusy: Double): Set[Int] = {
    var current = chosen
    var improved = true
    while (improved) {
      improved = false
      val currentSum = current.iterator.map(slots(_).lengthMinutes).sum
      val currentDiff = math.abs(currentSum.toDouble - targetBusy)
      val swap =
        current.iterator.flatMap { busy =>
          slots.indices.iterator.filterNot(current.contains).collect {
            case idle
                if math.abs(
                  (currentSum - slots(busy).lengthMinutes + slots(idle).lengthMinutes).toDouble - targetBusy,
                ) < currentDiff =>
              (busy, idle)
          }
        }.take(1).toList.headOption
      swap.foreach { case (busy, idle) =>
        current = current - busy + idle
        improved = true
      }
    }
    current
  }

  /** 同等长度的忙碌格与空闲格对调，只为减少来回跳；不改变忙碌总分钟。 */
  private def clusterSameLength(slots: Vector[Slot], chosen: Set[Int]): Set[Int] = {
    var current = chosen
    var improved = true
    while (improved) {
      improved = false
      val busy = current.toList.sorted
      val idle = slots.indices.filterNot(current.contains).toList
      val swap =
        busy.iterator.flatMap { b =>
          idle.iterator.collect {
            case i if slots(b).lengthMinutes == slots(i).lengthMinutes => (b, i)
          }
        }.find { case (b, i) =>
          runCount(current - b + i, slots.length) < runCount(current, slots.length)
        }
      swap.foreach { case (b, i) =>
        current = current - b + i
        improved = true
      }
    }
    current
  }

  private def runCount(chosen: Set[Int], slotCount: Int): Int = {
    var runs = 0
    var prev = false
    var i = 0
    while (i < slotCount) {
      val busy = chosen.contains(i)
      if (busy && !prev) runs += 1
      prev = busy
      i += 1
    }
    runs
  }
}
