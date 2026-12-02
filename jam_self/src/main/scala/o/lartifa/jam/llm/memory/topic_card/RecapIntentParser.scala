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

  // 带明确日期的复合时段必须排在无日期时段前面，避免「昨天晚上」误命中「晚上」
  private val RangePatterns: Seq[(Seq[String], String)] = Seq(
    Seq("昨天上午", "昨天早上", "昨日上午", "昨日早上") -> "yesterday_morning",
    Seq("昨天中午", "昨日中午") -> "yesterday_noon",
    Seq("昨天下午", "昨日下午") -> "yesterday_afternoon",
    Seq("昨天晚上", "昨日晚上", "昨晚") -> "yesterday_evening",
    Seq("昨天", "昨日") -> "yesterday",
    Seq("今天上午", "上午", "早上") -> "morning",
    Seq("今天中午", "中午") -> "noon",
    Seq("今天下午", "下午") -> "afternoon",
    Seq("今天晚上", "今晚", "晚上") -> "evening",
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
    val yesterday = day.minusDays(1)
    kind match {
      case "yesterday_morning" =>
        RecapRange("昨天上午", yesterday.atTime(6, 0), yesterday.atTime(12, 30))
      case "yesterday_noon" =>
        RecapRange("昨天中午", yesterday.atTime(11, 0), yesterday.atTime(14, 30))
      case "yesterday_afternoon" =>
        RecapRange("昨天下午", yesterday.atTime(13, 30), yesterday.atTime(19, 0))
      case "yesterday_evening" =>
        RecapRange("昨天晚上", yesterday.atTime(18, 0), yesterday.atTime(23, 59, 59))
      case "yesterday" =>
        RecapRange("昨天", yesterday.atStartOfDay(), yesterday.atTime(23, 59, 59))
      case "morning" =>
        RecapRange("今天上午", day.atTime(6, 0), day.atTime(12, 30))
      case "noon" =>
        RecapRange("今天中午", day.atTime(11, 0), day.atTime(14, 30))
      case "afternoon" =>
        RecapRange("今天下午", day.atTime(13, 30), day.atTime(19, 0))
      case "evening" =>
        if (now.getHour < 5)
          RecapRange("今晚", now.minusHours(12), now)
        else {
          val start = day.atTime(18, 0)
          val end = if (now.isAfter(start)) now else day.atTime(23, 59, 59)
          RecapRange("今天晚上", start, end)
        }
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
