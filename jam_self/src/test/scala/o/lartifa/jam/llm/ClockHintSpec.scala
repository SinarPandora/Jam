package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}

class ClockHintSpec extends AnyFlatSpec with Matchers {

  "ClockHint.line" should "format Asia/Shanghai wall clock" in {
    val when = ZonedDateTime.of(LocalDateTime.of(2026, 12, 1, 17, 3), ZoneId.of("Asia/Shanghai"))
    ClockHint.line(when) shouldBe "现在是：2026年12月1日 17:03"
  }

  it should "convert other zones into Asia/Shanghai" in {
    val utc = ZonedDateTime.of(LocalDateTime.of(2026, 12, 1, 9, 3), ZoneId.of("UTC"))
    ClockHint.line(utc) shouldBe "现在是：2026年12月1日 17:03"
  }
}
