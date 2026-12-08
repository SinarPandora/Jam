package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord

import java.time.{Duration, LocalDateTime}
import java.time.format.DateTimeFormatter

/**
 * 语义相似度 + 时间新鲜度混合排序与 prompt 格式化。
 */
object TopicCardRanker {
  private val TimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
  private val DayTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

  final case class Ranked(card: ChatTopicCardRecord, score: Double, similarity: Double)

  def hybridScore(
    similarity: Double,
    ageHours: Double,
    settings: TopicCardSettings,
  ): Double = {
    val half = math.max(0.5, settings.recencyHalfLifeHours)
    val recency = math.exp(-math.max(0.0, ageHours) * math.log(2.0) / half)
    settings.semanticWeight * similarity + settings.recencyWeight * recency
  }

  def rank(
    candidates: Seq[(ChatTopicCardRecord, Double)],
    now: LocalDateTime,
    settings: TopicCardSettings,
  ): Seq[Ranked] = {
    val min = settings.minSemanticScore
    val topK = math.max(0, settings.recallTopK)
    candidates
      .iterator
      .filter { case (_, sim) => sim >= min }
      .map { case (card, sim) =>
        val age = ageHours(card.lastActiveAt, now)
        Ranked(card, hybridScore(sim, age, settings), sim)
      }
      .toSeq
      .sortWith { (a, b) =>
        if (a.score != b.score) a.score > b.score
        else a.card.lastActiveAt.isAfter(b.card.lastActiveAt)
      }
      .take(topK)
  }

  /**
   * 只保留与最新一张卡同簇的话题：`last_active_at` 距最新卡不超过 slack 分钟。
   * slackMinutes ≤ 0 时原样返回。
   */
  def keepFreshestCluster(
    cards: Seq[ChatTopicCardRecord],
    slackMinutes: Int,
  ): Seq[ChatTopicCardRecord] = {
    if (slackMinutes <= 0 || cards.size <= 1) cards
    else {
      val freshest = cards.maxBy(_.lastActiveAt)
      val cutoff = freshest.lastActiveAt.minusMinutes(slackMinutes.toLong)
      cards.filter(c => !c.lastActiveAt.isBefore(cutoff))
    }
  }

  def formatCardsForPrompt(
    cards: Seq[ChatTopicCardRecord],
    now: LocalDateTime,
    maxChars: Int,
  ): String = {
    val budget = math.max(0, maxChars)
    if (budget == 0 || cards.isEmpty) ""
    else {
      val lines = cards.zipWithIndex.map { case (c, i) =>
        val span = timeSpanLabel(c.startedAt, c.lastActiveAt, now)
        val who =
          Option(c.participants).map(_.trim).filter(_.nonEmpty).map(p => s"（参与：$p）").getOrElse("")
        s"${i + 1}. [$span] ${c.title}$who：${c.summary}"
      }
      trimToBudget(lines, budget)
    }
  }

  def ageHours(at: LocalDateTime, now: LocalDateTime): Double = {
    val secs = Duration.between(at, now).getSeconds
    math.max(0.0, secs.toDouble / 3600.0)
  }

  def relativeDayLabel(at: LocalDateTime, now: LocalDateTime): String = {
    val day = at.toLocalDate
    val today = now.toLocalDate
    if (day == today) s"今天 ${at.format(TimeFmt)}"
    else if (day == today.minusDays(1)) s"昨天 ${at.format(TimeFmt)}"
    else {
      val days = Duration.between(day.atStartOfDay(), today.atStartOfDay()).toDays
      if (days > 1 && days <= 14) s"${days}天前 ${at.format(TimeFmt)}"
      else at.format(DayTimeFmt)
    }
  }

  private def timeSpanLabel(
    started: LocalDateTime,
    ended: LocalDateTime,
    now: LocalDateTime,
  ): String = {
    val a = relativeDayLabel(started, now)
    if (started.toLocalDate == ended.toLocalDate &&
      started.toLocalTime.withSecond(0).withNano(0) == ended.toLocalTime.withSecond(0).withNano(0)
    ) a
    else if (started.toLocalDate == ended.toLocalDate)
      s"${a.split(' ').head} ${started.format(TimeFmt)}-${ended.format(TimeFmt)}"
    else s"$a ~ ${relativeDayLabel(ended, now)}"
  }

  private def trimToBudget(lines: Seq[String], budget: Int): String = {
    val out = new StringBuilder
    var i = 0
    while (i < lines.size) {
      val line = lines(i)
      val next =
        if (out.isEmpty) line
        else s"${out.toString}\n$line"
      if (next.length > budget) {
        if (out.isEmpty) return line.take(budget)
        return out.toString
      }
      out.clear()
      out.append(next)
      i += 1
    }
    out.toString
  }
}
