package o.lartifa.jam.common.config

import com.typesafe.config.{Config, ConfigValue, ConfigValueType}
import o.lartifa.jam.common.util.BetterConfig.*
import o.lartifa.jam.llm.gate.ActivityCalendarLogic
import o.lartifa.jam.llm.gate.ActivityCalendarLogic.TimeRange

import java.time.DayOfWeek
import scala.jdk.CollectionConverters.*

/**
 * 全局忙碌钟点段：jam_config 的 `busy_periods`。
 * 钟点段为空则关闭，白天行为等同现在全活跃。
 * 未写 `days` 时每天都按钟点段判断；写了 `weekday` 则只在周一到周五生效。
 */
final case class BusyPeriodSettings(
  windows: List[TimeRange],
  periodMinutes: Int,
  busyRatio: Double,
  days: Set[DayOfWeek] = BusyPeriodSettings.EveryDay,
) {
  def enabled: Boolean = windows.nonEmpty && periodMinutes > 0 && days.nonEmpty
}

object BusyPeriodSettings {

  val EveryDay: Set[DayOfWeek] = DayOfWeek.values.toSet

  val Weekdays: Set[DayOfWeek] = Set(
    DayOfWeek.MONDAY,
    DayOfWeek.TUESDAY,
    DayOfWeek.WEDNESDAY,
    DayOfWeek.THURSDAY,
    DayOfWeek.FRIDAY,
  )

  val Disabled: BusyPeriodSettings =
    BusyPeriodSettings(windows = Nil, periodMinutes = 20, busyRatio = 0.7)

  def live: BusyPeriodSettings =
    try JamConfig.config.busyPeriods
    catch { case _: Throwable => Disabled }

  def fromRoot(config: Config): BusyPeriodSettings = {
    if (!config.hasPath("busy_periods")) Disabled
    else {
      val windows = readWindows(config)
      val period = math.max(1, config.getIntOrElse("busy_periods.period_minutes", 20))
      val ratio = clampRatio(config.getDoubleOrElse("busy_periods.busy_ratio", 0.7))
      val days = readDays(config)
      BusyPeriodSettings(windows, period, ratio, days)
    }
  }

  private def clampRatio(raw: Double): Double =
    if (raw.isNaN) 0.7 else math.max(0.0, math.min(1.0, raw))

  private def readWindows(config: Config): List[TimeRange] = {
    if (!config.hasPath("busy_periods.windows")) Nil
    else
      config.getList("busy_periods.windows").asScala.toList.flatMap(parseWindowValue)
  }

  private def readDays(config: Config): Set[DayOfWeek] = {
    if (!config.hasPath("busy_periods.days")) EveryDay
    else
      config.getValue("busy_periods.days").valueType() match {
        case ConfigValueType.STRING =>
          parseDaysToken(config.getString("busy_periods.days")).getOrElse(EveryDay)
        case ConfigValueType.LIST =>
          val parsed = config.getList("busy_periods.days").asScala.toList.flatMap(parseDaysValue)
          if (parsed.isEmpty) EveryDay else parsed.flatten.toSet
        case ConfigValueType.NUMBER =>
          parseDayNumber(config.getInt("busy_periods.days")).map(Set(_)).getOrElse(EveryDay)
        case _ => EveryDay
      }
  }

  private def parseDaysValue(value: ConfigValue): Option[Set[DayOfWeek]] =
    value.valueType() match {
      case ConfigValueType.STRING =>
        parseDaysToken(value.unwrapped().toString)
      case ConfigValueType.NUMBER =>
        parseDayNumber(value.unwrapped().asInstanceOf[Number].intValue).map(Set(_))
      case _ => None
    }

  private def parseDaysToken(raw: String): Option[Set[DayOfWeek]] = {
    val token = raw.trim
    token.toLowerCase match {
      case "weekday" | "weekdays" | "工作日" => Some(Weekdays)
      case "1-5"                           => Some(Weekdays)
      case other =>
        parseDayNumber(other).map(Set(_))
    }
  }

  private def parseDayNumber(raw: String): Option[DayOfWeek] =
    raw.trim.toIntOption.flatMap(parseDayNumber)

  private def parseDayNumber(n: Int): Option[DayOfWeek] =
    if (n >= 1 && n <= 7) Some(DayOfWeek.of(n)) else None

  private def parseWindowValue(value: ConfigValue): Option[TimeRange] =
    value.valueType() match {
      case ConfigValueType.LIST =>
        val parts = value.unwrapped().asInstanceOf[java.util.List[?]].asScala.toList.map(_.toString.trim)
        parsePair(parts)
      case ConfigValueType.STRING =>
        ActivityCalendarLogic.parseOneRange(value.unwrapped().toString.trim)
      case _ => None
    }

  private def parsePair(parts: List[String]): Option[TimeRange] =
    if (parts.length != 2) None
    else
      for {
        start <- ActivityCalendarLogic.parseHm(parts.head)
        end <- ActivityCalendarLogic.parseHm(parts(1))
        if start != end
      } yield TimeRange(start, end)
}
