package o.lartifa.jam.llm.memory.topic_card

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class RecapIntentParserSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 2, 15, 30)

  "RecapIntentParser.detect" should "parse common Chinese recap ranges" in {
    val noon = RecapIntentParser.detect("总结一下今天中午大家都说了什么", now).get
    noon.label shouldBe "今天中午"
    noon.start.getHour shouldBe 11
    noon.end.getHour shouldBe 14

    val morning = RecapIntentParser.detect("回顾一下上午聊了啥", now).get
    morning.label shouldBe "今天上午"

    val yesterday = RecapIntentParser.detect("昨天发生了什么梳理一下", now).get
    yesterday.label shouldBe "昨天"
    yesterday.start.toLocalDate shouldBe now.toLocalDate.minusDays(1)

    val recent = RecapIntentParser.detect("刚刚聊了什么总结一下", now).get
    recent.label shouldBe "刚刚"
  }

  it should "prioritize yesterday composite ranges over today time-of-day" in {
    val yEvening = RecapIntentParser.detect("总结一下昨天晚上聊了啥", now).get
    yEvening.label shouldBe "昨天晚上"
    yEvening.start shouldBe LocalDateTime.of(2026, 12, 1, 18, 0)
    yEvening.end shouldBe LocalDateTime.of(2026, 12, 1, 23, 59, 59)

    val lastNight = RecapIntentParser.detect("昨晚大家说了什么回顾一下", now).get
    lastNight.label shouldBe "昨天晚上"
    lastNight.start.toLocalDate shouldBe now.toLocalDate.minusDays(1)

    val yNoon = RecapIntentParser.detect("昨天中午讨论了什么总结一下", now).get
    yNoon.label shouldBe "昨天中午"
    yNoon.start shouldBe LocalDateTime.of(2026, 12, 1, 11, 0)
    yNoon.end shouldBe LocalDateTime.of(2026, 12, 1, 14, 30)
  }

  it should "never produce inverted ranges for evening or after-midnight queries" in {
    val earlyMorning = LocalDateTime.of(2026, 12, 3, 1, 20)
    val tonightLate = RecapIntentParser.detect("总结一下今晚聊了什么", earlyMorning).get
    tonightLate.start shouldBe earlyMorning.minusHours(12)
    tonightLate.end shouldBe earlyMorning
    tonightLate.start.isBefore(tonightLate.end) shouldBe true

    val afternoonAskEvening = RecapIntentParser.detect("今天晚上聊了啥总结一下", now).get
    afternoonAskEvening.start shouldBe LocalDateTime.of(2026, 12, 2, 18, 0)
    afternoonAskEvening.start.isBefore(afternoonAskEvening.end) shouldBe true
  }

  it should "ignore ordinary chat without recap intent" in {
    RecapIntentParser.detect("今天中午吃什么", now) shouldBe None
    RecapIntentParser.detect("绝区零好好玩", now) shouldBe None
  }
}
