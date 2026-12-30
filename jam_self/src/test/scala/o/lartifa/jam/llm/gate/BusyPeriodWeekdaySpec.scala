package o.lartifa.jam.llm.gate

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.llm.gate.ActivityCalendarLogic.{Period, TimeRange}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{DayOfWeek, LocalDate, LocalDateTime}

class BusyPeriodWeekdaySpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone
  private val afternoon = TimeRange(13 * 60, 16 * 60)
  private val weekdayAfternoon = BusyPeriodSettings(
    windows = List(afternoon),
    periodMinutes = 20,
    busyRatio = 1.0,
    days = BusyPeriodSettings.Weekdays,
  )
  private val everyDayAfternoon = BusyPeriodSettings(
    windows = List(afternoon),
    periodMinutes = 20,
    busyRatio = 1.0,
  )
  private val monday = LocalDate.of(2026, 6, 15)
  private val friday = LocalDate.of(2026, 6, 19)
  private val saturday = LocalDate.of(2026, 6, 13)
  private val sunday = LocalDate.of(2026, 6, 14)

  private def msAt(hour: Int, minute: Int, date: LocalDate): Long =
    LocalDateTime.of(date.getYear, date.getMonth, date.getDayOfMonth, hour, minute)
      .atZone(zone)
      .toInstant
      .toEpochMilli

  "BusyPeriodSettings.fromRoot" should "treat missing days as every day" in {
    val parsed = BusyPeriodSettings.fromRoot(
      ConfigFactory.parseString(
        """
          |busy_periods {
          |  windows = [ ["8:00", "11:30"], ["13:30", "18:30"] ]
          |  period_minutes = 20
          |  busy_ratio = 0.3
          |}
          |""".stripMargin,
      ),
    )
    parsed.days shouldBe BusyPeriodSettings.EveryDay
    parsed.windows shouldBe List(TimeRange(8 * 60, 11 * 60 + 30), TimeRange(13 * 60 + 30, 18 * 60 + 30))
  }

  it should "read weekday afternoon windows" in {
    val parsed = BusyPeriodSettings.fromRoot(
      ConfigFactory.parseString(
        """
          |busy_periods {
          |  days = "weekday"
          |  windows = [ ["13:00", "16:00"] ]
          |  period_minutes = 20
          |  busy_ratio = 0.3
          |}
          |""".stripMargin,
      ),
    )
    parsed.days shouldBe BusyPeriodSettings.Weekdays
    parsed.windows shouldBe List(afternoon)
    parsed.periodMinutes shouldBe 20
    parsed.busyRatio shouldBe 0.3
  }

  it should "accept 工作日 and a list of weekday numbers" in {
    val named = BusyPeriodSettings.fromRoot(
      ConfigFactory.parseString("""busy_periods { days = "工作日", windows = [ ["13:00", "16:00"] ] }"""),
    )
    named.days shouldBe BusyPeriodSettings.Weekdays
    val numbered = BusyPeriodSettings.fromRoot(
      ConfigFactory.parseString("""busy_periods { days = [1, 2, 3, 4, 5], windows = [ ["13:00", "16:00"] ] }"""),
    )
    numbered.days shouldBe BusyPeriodSettings.Weekdays
  }

  "periodAt with weekday days" should "be busy inside the window on Monday and Friday" in {
    monday.getDayOfWeek shouldBe DayOfWeek.MONDAY
    friday.getDayOfWeek shouldBe DayOfWeek.FRIDAY
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(13, 0, monday)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(15, 59, monday)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(14, 0, friday)) shouldBe Period.Busy
  }

  it should "stay active outside the window on a weekday" in {
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(12, 59, monday)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(16, 0, monday)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(9, 0, friday)) shouldBe Period.Active
  }

  it should "stay active on Saturday and Sunday at the same clock time" in {
    saturday.getDayOfWeek shouldBe DayOfWeek.SATURDAY
    sunday.getDayOfWeek shouldBe DayOfWeek.SUNDAY
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(13, 0, saturday)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(14, 0, saturday)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(15, 59, saturday)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(weekdayAfternoon, msAt(14, 0, sunday)) shouldBe Period.Active
  }

  "old clock-only windows" should "still apply on Saturday and Sunday" in {
    BusyPeriodLogic.periodAt(everyDayAfternoon, msAt(14, 0, saturday)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(everyDayAfternoon, msAt(14, 0, sunday)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(everyDayAfternoon, msAt(12, 0, saturday)) shouldBe Period.Active
  }

  it should "use Asia/Shanghai, not the machine default zone" in {
    val shanghaiSaturdayAfternoon =
      LocalDateTime.of(2026, 6, 13, 14, 0).atZone(zone).toInstant.toEpochMilli
    BusyPeriodLogic.periodAt(weekdayAfternoon, shanghaiSaturdayAfternoon) shouldBe Period.Active
    val shanghaiMondayAfternoon =
      LocalDateTime.of(2026, 6, 15, 14, 0).atZone(zone).toInstant.toEpochMilli
    BusyPeriodLogic.periodAt(weekdayAfternoon, shanghaiMondayAfternoon) shouldBe Period.Busy
  }
}
