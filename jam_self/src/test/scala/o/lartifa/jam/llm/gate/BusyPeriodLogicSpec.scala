package o.lartifa.jam.llm.gate

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.llm.gate.ActivityCalendarLogic.{Period, TimeRange}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{LocalDate, LocalDateTime}

class BusyPeriodLogicSpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone
  private val morning = TimeRange(8 * 60, 11 * 60 + 30)
  private val afternoon = TimeRange(13 * 60 + 30, 17 * 60 + 30)
  private val settings = BusyPeriodSettings(List(morning, afternoon), periodMinutes = 20, busyRatio = 0.7)
  private val day = LocalDate.of(2026, 6, 15)

  private def msAt(hour: Int, minute: Int, date: LocalDate = day): Long =
    LocalDateTime.of(date.getYear, date.getMonth, date.getDayOfMonth, hour, minute)
      .atZone(zone)
      .toInstant
      .toEpochMilli

  "BusyPeriodSettings.fromRoot" should "read jam_config windows, N and P" in {
    val conf = ConfigFactory.parseString(
      """
        |busy_periods {
        |  windows = [ ["8:00", "11:30"], ["13:30", "17:30"] ]
        |  period_minutes = 20
        |  busy_ratio = 0.7
        |}
        |""".stripMargin,
    )
    val parsed = BusyPeriodSettings.fromRoot(conf)
    parsed.windows shouldBe List(morning, afternoon)
    parsed.periodMinutes shouldBe 20
    parsed.busyRatio shouldBe 0.7
    parsed.enabled shouldBe true
  }

  it should "stay disabled when windows are missing or empty" in {
    BusyPeriodSettings.fromRoot(ConfigFactory.parseString("character.name = x")).enabled shouldBe false
    BusyPeriodSettings
      .fromRoot(ConfigFactory.parseString("busy_periods { windows = [] }"))
      .enabled shouldBe false
  }

  "shipped jam_config.conf" should "enable the decided busy periods" in {
    val candidates = List(
      "jam_self/conf/ssdl/config/jam_config.conf",
      "conf/ssdl/config/jam_config.conf",
    )
    val path = candidates.map(java.nio.file.Paths.get(_)).find(java.nio.file.Files.exists(_)).get
    val parsed = BusyPeriodSettings.fromRoot(ConfigFactory.parseFile(path.toFile))
    parsed.windows shouldBe List(morning, afternoon)
    parsed.periodMinutes shouldBe 20
    parsed.busyRatio shouldBe 0.7
  }

  "periodAt" should "be active outside windows and when disabled" in {
    BusyPeriodLogic.periodAt(settings, msAt(7, 59)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(settings, msAt(11, 30)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(settings, msAt(12, 0)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(settings, msAt(13, 29)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(settings, msAt(17, 30)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(BusyPeriodSettings.Disabled, msAt(10, 0)) shouldBe Period.Active
  }

  it should "keep the same busy/active pattern on the same day" in {
    val first = (8 * 60 until 11 * 60 + 30).map(m => BusyPeriodLogic.periodAt(settings, msAt(m / 60, m % 60)))
    val again = (8 * 60 until 11 * 60 + 30).map(m => BusyPeriodLogic.periodAt(settings, msAt(m / 60, m % 60)))
    first shouldBe again
    first.exists(_ == Period.Busy) shouldBe true
    first.exists(_ == Period.Active) shouldBe true
  }

  "busy quota" should "keep each window close to P" in {
    List(morning, afternoon).foreach { range =>
      val duration = BusyPeriodLogic.windowDurationMinutes(range)
      val busy = BusyPeriodLogic.busyMinutes(range, settings, day)
      val target = duration * settings.busyRatio
      math.abs(busy.toDouble - target) should be < settings.periodMinutes.toDouble
    }
  }

  it should "stay close to P across several days" in {
    (0 until 14).foreach { offset =>
      val date = day.plusDays(offset.toLong)
      List(morning, afternoon).foreach { range =>
        val duration = BusyPeriodLogic.windowDurationMinutes(range)
        val busy = BusyPeriodLogic.busyMinutes(range, settings, date)
        val target = duration * settings.busyRatio
        math.abs(busy.toDouble - target) should be < settings.periodMinutes.toDouble
      }
    }
  }

  it should "treat P=0 as never busy and P=1 as always busy inside the window" in {
    val never = settings.copy(busyRatio = 0.0)
    val always = settings.copy(busyRatio = 1.0)
    BusyPeriodLogic.periodAt(never, msAt(9, 0)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(always, msAt(9, 0)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(always, msAt(12, 0)) shouldBe Period.Active
  }

  "overlapping windows" should "count a minute busy if any covering window is busy" in {
    val left = TimeRange(8 * 60, 10 * 60)
    val right = TimeRange(9 * 60, 11 * 60)
    val overlapAlways = BusyPeriodSettings(List(left, right), 20, 1.0)
    val overlapNever = BusyPeriodSettings(List(left, right), 20, 0.0)
    BusyPeriodLogic.periodAt(overlapAlways, msAt(9, 30)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(overlapNever, msAt(9, 30)) shouldBe Period.Active
    BusyPeriodLogic.periodAt(overlapAlways, msAt(8, 30)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(overlapAlways, msAt(10, 30)) shouldBe Period.Busy
  }

  "overnight window" should "use the start date as the occurrence" in {
    val overnight = TimeRange(22 * 60, 1 * 60)
    val overnightSettings = BusyPeriodSettings(List(overnight), 20, 1.0)
    BusyPeriodLogic.periodAt(overnightSettings, msAt(22, 0)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(overnightSettings, msAt(0, 30)) shouldBe Period.Busy
    BusyPeriodLogic.periodAt(overnightSettings, msAt(1, 0)) shouldBe Period.Active
    BusyPeriodLogic.occurrenceDate(overnight, day, 30) shouldBe day.minusDays(1)
  }

  "modeAt" should "map busy to BusyIn and idle to Unset" in {
    val always = settings.copy(busyRatio = 1.0)
    BusyPeriodLogic.modeAt(always, msAt(9, 0)) shouldBe a[ActivityCalendarLogic.CalendarMode.BusyIn]
    BusyPeriodLogic.modeAt(always, msAt(12, 0)) shouldBe ActivityCalendarLogic.CalendarMode.Unset
  }
}
