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
    useNeuronRelevance = false,
  )

  private def slot(
    last: Long = 0L,
    spoke: List[Long] = Nil,
    human: Int = 0,
  ): GateDecisionLogic.SlotView =
    GateDecisionLogic.SlotView(last, spoke, human)

  "GateDecisionLogic" should "skip when rate limit hit" in {
    val recent = List(now - 1000, now - 2000, now - 3000, now - 4000)
    GateDecisionLogic.decide(settings, slot(spoke = recent, human = 99), now, weakHit = true, neuronHit = false) shouldBe
      Skip("速率上限 4/min")
  }

  it should "skip in cooldown before silence quota" in {
    GateDecisionLogic.decide(
      settings,
      slot(last = now - 1000, human = 2),
      now,
      weakHit = false,
      neuronHit = false,
    ) shouldBe Skip("冷却中 8000ms")
  }

  it should "engage on silence even in cooldown" in {
    GateDecisionLogic.decide(
      settings,
      slot(last = now - 1000, human = 6),
      now,
      weakHit = false,
      neuronHit = false,
    ) shouldBe Engage
  }

  it should "engage on weak relevance outside cooldown" in {
    GateDecisionLogic.decide(
      settings,
      slot(last = now - 20_000, human = 1),
      now,
      weakHit = true,
      neuronHit = false,
    ) shouldBe Engage
  }

  it should "skip when no relevance and below silence" in {
    GateDecisionLogic.decide(
      settings,
      slot(last = now - 20_000, human = 2),
      now,
      weakHit = false,
      neuronHit = false,
    ) shouldBe Skip("无相关性且未达沉默配额")
  }

  it should "engage on neuron hit when enabled" in {
    val neuronSettings = settings.copy(useNeuronRelevance = true, useWeakRelevance = false)
    GateDecisionLogic.decide(
      neuronSettings,
      slot(last = now - 20_000, human = 1),
      now,
      weakHit = false,
      neuronHit = true,
    ) shouldBe Engage
  }
}
