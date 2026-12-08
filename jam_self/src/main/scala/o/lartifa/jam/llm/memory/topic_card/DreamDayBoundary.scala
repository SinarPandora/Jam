package o.lartifa.jam.llm.memory.topic_card

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}

/**
 * 就寝推梦的「梦日」起点：不晚于 sleepAt 的最近一个日界时刻。
 * 规则：sleepAt 正好落在日界点时，从该时刻起算新的一天。
 */
object DreamDayBoundary {

  /**
   * @param sleepAt 就寝时刻（带时区）
   * @param hour    日界整点（0–23），默认 2
   */
  def dayStart(sleepAt: ZonedDateTime, hour: Int): ZonedDateTime = {
    val h = math.max(0, math.min(23, hour))
    val todayBoundary = sleepAt.toLocalDate.atTime(h, 0).atZone(sleepAt.getZone)
    if (!sleepAt.isBefore(todayBoundary)) todayBoundary
    else todayBoundary.minusDays(1)
  }

  def dayStartLocal(
    sleepAt: LocalDateTime,
    hour: Int,
    zone: ZoneId,
  ): LocalDateTime =
    dayStart(sleepAt.atZone(zone), hour).toLocalDateTime

  def zoneOf(raw: String): ZoneId = {
    val name = Option(raw).map(_.trim).filter(_.nonEmpty).getOrElse("Asia/Shanghai")
    try ZoneId.of(name)
    catch { case _: Exception => ZoneId.of("Asia/Shanghai") }
  }
}
