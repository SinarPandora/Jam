package o.lartifa.jam.llm.memory.topic_card

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}

/**
 * 就寝推梦的「梦日」起点：就寝日当日日界整点再往前一天。
 *
 * 生产就寝 cron 在日界整点（默认 2 时）触发，选题却在夜间整理跑完后才取样，
 * `now` 常落到 02:03 一类尾巴。若把起点定在「不晚于 now 的最近日界」，
 * 窗口会缩成日界后几分钟，白天话题全被丢掉。因此始终从「上一完整梦日」起算。
 */
object DreamDayBoundary {

  /**
   * @param sleepAt 就寝时刻（带时区；可为整理结束后的取样时刻）
   * @param hour    日界整点（0–23），默认 2
   */
  def dayStart(sleepAt: ZonedDateTime, hour: Int): ZonedDateTime = {
    val h = math.max(0, math.min(23, hour))
    val todayBoundary = sleepAt.toLocalDate.atTime(h, 0).atZone(sleepAt.getZone)
    todayBoundary.minusDays(1)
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
