package o.lartifa.jam.llm

import java.time.format.DateTimeFormatter
import java.time.{ZoneId, ZonedDateTime}
import java.util.Locale

/**
 * 闲聊 / 裁判用的墙上时钟提示。固定 Asia/Shanghai，避免模型把晚饭当午饭。
 */
object ClockHint {
  val Zone: ZoneId = ZoneId.of("Asia/Shanghai")

  private val Fmt: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.CHINA)

  def line(now: ZonedDateTime = ZonedDateTime.now(Zone)): String =
    s"现在是：${now.withZoneSameInstant(Zone).format(Fmt)}"
}
