package o.lartifa.jam.model.tasks

import cn.hutool.cron.pattern.CronPattern

import java.time.Instant
import java.util.Calendar

/**
 * 用 Hutool CronPattern 算「下次触发」（#42）。
 * 不启动 CronUtil 调度器；兼容 STDL 5 段与生物钟 Quartz `?`。
 *
 * Author: sinar
 * 2026/11/29
 */
object CronNextFire {

  def parse(cron: String): CronPattern = CronPattern.of(cron.trim)

  /**
   * @param from 不含该时刻本身（已到期则往后跳）
   */
  def after(cron: String, from: Instant): Instant = {
    val pattern = parse(cron)
    val cal = Calendar.getInstance()
    cal.setTimeInMillis(from.toEpochMilli)
    val next = pattern.nextMatchAfter(cal)
    val millis = next.getTimeInMillis
    if (millis <= from.toEpochMilli) {
      cal.setTimeInMillis(from.toEpochMilli)
      cal.add(Calendar.SECOND, 1)
      pattern.nextMatchAfter(cal).toInstant
    } else {
      next.toInstant
    }
  }
}
