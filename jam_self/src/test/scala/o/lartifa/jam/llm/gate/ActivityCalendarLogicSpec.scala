package o.lartifa.jam.llm.gate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{LocalDateTime, ZoneId}

class ActivityCalendarLogicSpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone

  private def msAt(hour: Int, minute: Int): Long =
    LocalDateTime
      .of(2026, 6, 15, hour, minute)
      .atZone(zone)
      .toInstant
      .toEpochMilli

  "ActivityCalendarLogic keys" should "match SXDL 活跃忙碌 vars" in {
    ActivityCalendarLogic.ModeKey shouldBe "活跃忙碌_模式"
    ActivityCalendarLogic.RangesKey shouldBe "活跃忙碌_时段"
    zone shouldBe ZoneId.of("Asia/Shanghai")
  }

  "modeOf" should "treat off/empty/missing ranges as Unset (full active)" in {
    import ActivityCalendarLogic.CalendarMode
    ActivityCalendarLogic.modeOf(None, None) shouldBe CalendarMode.Unset
    ActivityCalendarLogic.modeOf(Some("off"), Some("09:00-12:00")) shouldBe CalendarMode.Unset
    ActivityCalendarLogic.modeOf(Some("busy"), None) shouldBe CalendarMode.Unset
    ActivityCalendarLogic.modeOf(Some("busy"), Some("")) shouldBe CalendarMode.Unset
    ActivityCalendarLogic.modeOf(Some("none"), Some("09:00-12:00")) shouldBe CalendarMode.Unset
    ActivityCalendarLogic.modeOf(Some("0"), Some("09:00-12:00")) shouldBe CalendarMode.Unset
  }

  it should "build BusyIn / ActiveIn from mode + ranges" in {
    import ActivityCalendarLogic.CalendarMode
    ActivityCalendarLogic.modeOf(Some("busy"), Some("09:00-12:00,14:00-18:00")) shouldBe a[CalendarMode.BusyIn]
    ActivityCalendarLogic.modeOf(Some("active"), Some("08:00-22:00")) shouldBe a[CalendarMode.ActiveIn]
  }

  "TimeRange" should "be left-closed right-open and allow overnight" in {
    val day = ActivityCalendarLogic.TimeRange(9 * 60, 12 * 60)
    day.contains(9 * 60) shouldBe true
    day.contains(11 * 60 + 59) shouldBe true
    day.contains(12 * 60) shouldBe false

    val overnight = ActivityCalendarLogic.TimeRange(22 * 60, 8 * 60)
    overnight.contains(22 * 60) shouldBe true
    overnight.contains(23 * 60) shouldBe true
    overnight.contains(0) shouldBe true
    overnight.contains(7 * 60 + 59) shouldBe true
    overnight.contains(8 * 60) shouldBe false
    overnight.contains(12 * 60) shouldBe false
  }

  "periodAt" should "map busy/active modes against Asia/Shanghai wall clock" in {
    import ActivityCalendarLogic.{CalendarMode, Period}
    val busy = CalendarMode.BusyIn(List(ActivityCalendarLogic.TimeRange(9 * 60, 12 * 60)))
    ActivityCalendarLogic.periodAt(busy, msAt(10, 0)) shouldBe Period.Busy
    ActivityCalendarLogic.periodAt(busy, msAt(13, 0)) shouldBe Period.Active

    val active = CalendarMode.ActiveIn(List(ActivityCalendarLogic.TimeRange(8 * 60, 22 * 60)))
    ActivityCalendarLogic.periodAt(active, msAt(10, 0)) shouldBe Period.Active
    ActivityCalendarLogic.periodAt(active, msAt(23, 0)) shouldBe Period.Busy

    ActivityCalendarLogic.periodAt(CalendarMode.Unset, msAt(3, 0)) shouldBe Period.Active
  }
}
