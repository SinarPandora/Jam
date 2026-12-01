package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyThinkStatsSpec extends AnyFlatSpec with Matchers {

  "ReplyThinkStats.inCooldown" should "block repeated normal deepThink inside window and expire afterwards" in {
    val chatKey = s"group_think_spec_${System.nanoTime()}"
    ReplyThinkStats.inCooldown(chatKey, 120_000L, nowMs = 1_000_000L) shouldBe false

    ReplyThinkStats.recordSent(chatKey, nowMs = 1_000_000L)
    ReplyThinkStats.sessionSent(chatKey) shouldBe 1L
    ReplyThinkStats.inCooldown(chatKey, 120_000L, nowMs = 1_050_000L) shouldBe true
    ReplyThinkStats.inCooldown(chatKey, 120_000L, nowMs = 1_120_000L) shouldBe false
    ReplyThinkStats.inCooldown(chatKey, 0L, nowMs = 1_000_001L) shouldBe false
  }
}
