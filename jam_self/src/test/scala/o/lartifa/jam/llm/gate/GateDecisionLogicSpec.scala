package o.lartifa.jam.llm.gate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GateDecisionLogicSpec extends AnyFlatSpec with Matchers {

  private val now = 1_000_000L
  private val settings = GateSettings(
    cooldownMs = 8000L,
    maxRepliesPerMin = 4,
    silenceHumanMsgs = 6,
    useWeakRelevance = true,
    useNeuronRelevance = true,
  )

  private def slot(
    last: Long = 0L,
    spoke: List[Long] = Nil,
    human: Int = 0,
  ): GateDecisionLogic.SlotView =
    GateDecisionLogic.SlotView(last, spoke, human)

  "GateDecisionLogic" should "skip when rate limit hit" in {
    val recent = List(now - 1000, now - 2000, now - 3000, now - 4000)
    GateDecisionLogic.decide(settings, slot(spoke = recent, human = 99), now) shouldBe
      Skip("速率上限 4/min")
  }

  it should "skip during cooldown even after many human messages" in {
    GateDecisionLogic.decide(settings, slot(last = now - 1000, human = 20), now) shouldBe
      Skip("冷却中 8000ms")
  }

  it should "engage when cooldown and rate are clear" in {
    GateDecisionLogic.decide(settings, slot(last = now - 20_000, human = 1), now) shouldBe Engage
  }
}
