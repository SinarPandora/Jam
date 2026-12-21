package o.lartifa.jam.common.config

import com.typesafe.config.{Config, ConfigValue, ConfigValueType}
import o.lartifa.jam.common.util.BetterConfig.*
import o.lartifa.jam.llm.gate.ActivityCalendarLogic
import o.lartifa.jam.llm.gate.ActivityCalendarLogic.TimeRange

import scala.jdk.CollectionConverters.*

/**
 * 全局忙碌钟点段：jam_config 的 `busy_periods`。
 * 钟点段为空则关闭，白天行为等同现在全活跃。
 */
final case class BusyPeriodSettings(
  windows: List[TimeRange],
  periodMinutes: Int,
  busyRatio: Double,
) {
  def enabled: Boolean = windows.nonEmpty && periodMinutes > 0
}

object BusyPeriodSettings {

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
      BusyPeriodSettings(windows, period, ratio)
    }
  }

  private def clampRatio(raw: Double): Double =
    if (raw.isNaN) 0.7 else math.max(0.0, math.min(1.0, raw))

  private def readWindows(config: Config): List[TimeRange] = {
    if (!config.hasPath("busy_periods.windows")) Nil
    else
      config.getList("busy_periods.windows").asScala.toList.flatMap(parseWindowValue)
  }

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
