package o.lartifa.jam.llm

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import scala.util.Try

/**
 * 主人「提醒」指令的时间解析（相对 / 绝对）。
 */
object RemindTimeParse {

  private val Relative =
    """^(\d+)\s*(分钟|小时|天|分|时)$""".r
  private val AbsoluteFormats = List(
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
  )

  def parse(raw: String, now: LocalDateTime = LocalDateTime.now()): Option[LocalDateTime] = {
    val text = Option(raw).map(_.trim).getOrElse("")
    if (text.isEmpty) None
    else
      text match {
        case Relative(n, unit) =>
          Try(n.toLong).toOption.filter(_ > 0).map { amount =>
            unit match {
              case "分钟" | "分" => now.plusMinutes(amount)
              case "小时" | "时" => now.plusHours(amount)
              case "天"          => now.plusDays(amount)
              case _            => now
            }
          }
        case _ =>
          AbsoluteFormats.view
            .map(fmt => Try(LocalDateTime.parse(text, fmt)).toOption)
            .collectFirst { case Some(t) => t }
      }
  }
}
