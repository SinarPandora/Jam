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

  it should "ignore ordinary chat without recap intent" in {
    RecapIntentParser.detect("今天中午吃什么", now) shouldBe None
    RecapIntentParser.detect("绝区零好好玩", now) shouldBe None
  }
}
