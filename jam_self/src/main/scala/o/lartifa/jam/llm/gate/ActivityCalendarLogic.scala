package o.lartifa.jam.llm.gate

import java.time.{LocalTime, ZoneId}

/**
 * 群聊 LLM 活跃/忙碌日历纯逻辑（单测用）。
 *
 * 变量约定（与 SXDL `global_group/活跃忙碌.ssdl` 对齐，当前群 `$vars`）：
 * - [[ModeKey]]（`活跃忙碌_模式`）：`off` / 缺省 / 空 → 未设（全活跃）；
 *   `active` → 时段内活跃、其余忙；`busy` → 时段内忙、其余活跃
 * - [[RangesKey]]（`活跃忙碌_时段`）：`HH:mm-HH:mm[,HH:mm-HH:mm]*`；
 *   Asia/Shanghai；左闭右开；跨午夜如 `22:00-08:00`；无时段视为未设
 */
object ActivityCalendarLogic {

  val ModeKey: String = "活跃忙碌_模式"
  val RangesKey: String = "活跃忙碌_时段"

  /** 与 SXDL / 生产 bot 一致，按 Asia/Shanghai 墙钟解析。 */
  val DefaultZone: ZoneId = ZoneId.of("Asia/Shanghai")

  sealed trait CalendarMode
  object CalendarMode {
    /** 未设日历：行为等同现网全活跃。 */
    case object Unset extends CalendarMode
    final case class BusyIn(ranges: List[TimeRange]) extends CalendarMode
    final case class ActiveIn(ranges: List[TimeRange]) extends CalendarMode
  }

  sealed trait Period
  object Period {
    case object Active extends Period
    case object Busy extends Period
  }

  /** 半开区间 [start, end)；跨午夜 start > end。 */
  final case class TimeRange(startMinute: Int, endMinute: Int) {
    def contains(minuteOfDay: Int): Boolean =
      if (startMinute == endMinute) false
      else if (startMinute < endMinute)
        minuteOfDay >= startMinute && minuteOfDay < endMinute
      else
        minuteOfDay >= startMinute || minuteOfDay < endMinute
  }

  /** 规范化模式：off/none/0/空 → None；active/busy → Some。 */
  def parseMode(raw: Option[String]): Option[String] = {
    val v = raw.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("")
    v match {
      case "" | "off" | "none" | "0" => None
      case "busy" | "active"         => Some(v)
      case _                         => None
    }
  }

  def parseRanges(raw: Option[String]): List[TimeRange] =
    raw.map(_.trim).filter(_.nonEmpty).toList
      .flatMap(_.split("[,;，；]").iterator.map(_.trim).filter(_.nonEmpty).toList)
      .flatMap(parseOneRange)

  def parseOneRange(token: String): Option[TimeRange] = {
    val parts = token.split("-", 2).map(_.trim)
    if (parts.length != 2) None
    else
      for {
        start <- parseHm(parts(0))
        end <- parseHm(parts(1))
      } yield TimeRange(start, end)
  }

  def parseHm(hm: String): Option[Int] = {
    val bits = hm.split(":", 2).map(_.trim)
    if (bits.length != 2) None
    else
      for {
        h <- bits(0).toIntOption if h >= 0 && h <= 23
        m <- bits(1).toIntOption if m >= 0 && m <= 59
      } yield h * 60 + m
  }

  /**
   * mode 空/off 或 ranges 空 → Unset；
   * mode=busy → BusyIn；mode=active → ActiveIn。
   */
  def modeOf(modeRaw: Option[String], rangesRaw: Option[String]): CalendarMode = {
    val ranges = parseRanges(rangesRaw)
    if (ranges.isEmpty) CalendarMode.Unset
    else
      parseMode(modeRaw) match {
        case Some("busy")   => CalendarMode.BusyIn(ranges)
        case Some("active") => CalendarMode.ActiveIn(ranges)
        case _              => CalendarMode.Unset
      }
  }

  def periodAt(
    mode: CalendarMode,
    nowMs: Long,
    zone: ZoneId = DefaultZone,
  ): Period =
    mode match {
      case CalendarMode.Unset => Period.Active
      case CalendarMode.BusyIn(ranges) =>
        if (inAnyRange(ranges, nowMs, zone)) Period.Busy else Period.Active
      case CalendarMode.ActiveIn(ranges) =>
        if (inAnyRange(ranges, nowMs, zone)) Period.Active else Period.Busy
    }

  def inAnyRange(ranges: List[TimeRange], nowMs: Long, zone: ZoneId): Boolean = {
    val local = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalTime
    val minute = local.getHour * 60 + local.getMinute
    ranges.exists(_.contains(minute))
  }

  /** 测试用：由 LocalTime 构造分钟。 */
  def minuteOf(t: LocalTime): Int = t.getHour * 60 + t.getMinute

  def isCalendarConfigured(mode: CalendarMode): Boolean =
    mode != CalendarMode.Unset
}
