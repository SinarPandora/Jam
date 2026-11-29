package o.lartifa.jam.model.tasks

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.time.Instant
import java.util.Calendar

/**
 * #42：5 段 STDL 与 Quartz `?` 都能算出「之后」的触发点。
 */
@RunWith(classOf[JUnitRunner])
class CronNextFireSpec extends AnyFlatSpec with Matchers {

  "CronNextFire" should "advance 5-field STDL minute crons" in {
    val from = Instant.parse("2026-11-29T12:10:05Z")
    val next = CronNextFire.after("*/3 * * * *", from)
    next.isAfter(from) shouldBe true
    val cal = Calendar.getInstance()
    cal.setTimeInMillis(next.toEpochMilli)
    cal.get(Calendar.MINUTE) % 3 shouldBe 0
    cal.get(Calendar.SECOND) shouldBe 0
  }

  it should "parse quartz biochronometer with ?" in {
    val from = Instant.parse("2026-11-29T12:10:05Z")
    val next = CronNextFire.after("0 0 8 * * ?", from)
    next.isAfter(from) shouldBe true
    val cal = Calendar.getInstance()
    cal.setTimeInMillis(next.toEpochMilli)
    cal.get(Calendar.HOUR_OF_DAY) shouldBe 8
    cal.get(Calendar.MINUTE) shouldBe 0
    cal.get(Calendar.SECOND) shouldBe 0
  }

  it should "step quartz every-second pattern forward" in {
    val from = Instant.parse("2026-11-29T12:10:05Z")
    val next = CronNextFire.after("* * * * * ?", from)
    next.toEpochMilli should be > from.toEpochMilli
  }
}
