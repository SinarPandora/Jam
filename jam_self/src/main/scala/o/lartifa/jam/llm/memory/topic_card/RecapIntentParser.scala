package o.lartifa.jam.llm.memory.topic_card

import java.time.LocalDateTime

/**
 * 识别「总结 / 回顾 + 时间段」意图，推算查询区间。
 */
object RecapIntentParser {

  private val IntentMarkers: Seq[String] = Seq(
    "总结", "回顾", "梳理", "概括", "复盘",
    "聊了啥", "聊了什么", "说了啥", "说了什么",
    "讨论了啥", "讨论了什么", "发生什么", "发生了什么",
  )

  private val RangePatterns: Seq[(Seq[String], String)] = Seq(
    Seq("今天上午", "上午", "早上") -> "morning",
    Seq("今天中午", "中午") -> "noon",
    Seq("今天下午", "下午") -> "afternoon",
    Seq("今天晚上", "今晚", "晚上") -> "evening",
    Seq("昨天", "昨日") -> "yesterday",
    Seq("刚刚", "刚才", "最近") -> "recent",
    Seq("这一天", "这半天", "今天") -> "today",
  )

  def detect(text: String, now: LocalDateTime): Option[RecapRange] = {
    val t = Option(text).map(_.replaceAll("\\s+", "")).getOrElse("")
    if (t.isEmpty) None
    else if (!IntentMarkers.exists(t.contains)) None
    else {
      val kind = RangePatterns
        .collectFirst {
          case (keys, k) if keys.exists(t.contains) => k
        }
        .getOrElse("")
      if (kind.isEmpty) None
      else Some(rangeOf(kind, now))
    }
  }

  private def rangeOf(kind: String, now: LocalDateTime): RecapRange = {
    val day = now.toLocalDate
    kind match {
      case "morning" =>
        RecapRange("今天上午", day.atTime(6, 0), day.atTime(12, 30))
      case "noon" =>
        RecapRange("今天中午", day.atTime(11, 0), day.atTime(14, 30))
      case "afternoon" =>
        RecapRange("今天下午", day.atTime(13, 30), day.atTime(19, 0))
      case "evening" =>
        RecapRange("今天晚上", day.atTime(18, 0), now)
      case "yesterday" =>
        val y = day.minusDays(1)
        RecapRange("昨天", y.atStartOfDay(), y.atTime(23, 59, 59))
      case "recent" =>
        RecapRange("刚刚", now.minusHours(2), now)
      case _ =>
        // 今天；凌晨说「今天/今晚」回看最近 12 小时
        if (now.getHour < 5)
          RecapRange("今天", now.minusHours(12), now)
        else
          RecapRange("今天", day.atStartOfDay(), now)
    }
  }
}
