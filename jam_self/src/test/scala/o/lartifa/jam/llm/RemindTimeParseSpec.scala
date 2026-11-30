package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class RemindTimeParseSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 11, 30, 20, 0)

  "RemindTimeParse" should "parse relative offsets" in {
    RemindTimeParse.parse("30分钟", now).get shouldBe now.plusMinutes(30)
    RemindTimeParse.parse("2小时", now).get shouldBe now.plusHours(2)
    RemindTimeParse.parse("1天", now).get shouldBe now.plusDays(1)
  }

  it should "parse absolute local datetimes" in {
    RemindTimeParse.parse("2026-12-01 21:30", now).get shouldBe LocalDateTime.of(2026, 12, 1, 21, 30)
  }

  it should "reject garbage" in {
    RemindTimeParse.parse("后天吧", now) shouldBe None
    RemindTimeParse.parse("", now) shouldBe None
  }
}
