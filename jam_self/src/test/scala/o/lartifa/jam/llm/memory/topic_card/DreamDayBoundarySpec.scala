package o.lartifa.jam.llm.memory.topic_card

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}

class DreamDayBoundarySpec extends AnyFlatSpec with Matchers {

  private val zone = ZoneId.of("Asia/Shanghai")
  private val hour = 2

  private def at(date: String, time: String): ZonedDateTime =
    LocalDateTime.parse(s"${date}T$time").atZone(zone)

  "DreamDayBoundary.dayStart" should "use yesterday 02:00 when sleeping at 01:30" in {
    val sleep = at("2026-12-08", "01:30:00")
    DreamDayBoundary.dayStart(sleep, hour) shouldBe at("2026-12-07", "02:00:00")
  }

  it should "use today 02:00 when sleeping exactly at 02:00" in {
    val sleep = at("2026-12-08", "02:00:00")
    DreamDayBoundary.dayStart(sleep, hour) shouldBe at("2026-12-08", "02:00:00")
  }

  it should "use today 02:00 when sleeping at 03:00 (covers pre-boundary chat)" in {
    val sleep = at("2026-12-08", "03:00:00")
    DreamDayBoundary.dayStart(sleep, hour) shouldBe at("2026-12-08", "02:00:00")
  }

  it should "fall back to Asia/Shanghai for blank zone" in {
    DreamDayBoundary.zoneOf("") shouldBe ZoneId.of("Asia/Shanghai")
    DreamDayBoundary.zoneOf("bogus/Zone") shouldBe ZoneId.of("Asia/Shanghai")
  }
}
