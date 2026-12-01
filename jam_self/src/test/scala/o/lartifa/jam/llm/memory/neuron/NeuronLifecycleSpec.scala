package o.lartifa.jam.llm.memory.neuron

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NeuronLifecycleSpec extends AnyFlatSpec with Matchers {

  private val settings = NeuronMemorySettings(
    activeTimeLimit = 3,
    activationKeep = 2,
    tempGcLimit = 2,
    wallIdleMs = 0,
    maxActive = 2,
  )

  private def neu(
    id: String,
    zone: NeuronZone,
    time: Int,
    act: Int,
  ): Neuron =
    Neuron(
      id = id,
      topicEmbedding = Array(1f),
      topicLabel = id,
      snippets = Vector("x"),
      zone = zone,
      timeCounter = time,
      activationCounter = act,
      lastActiveAtMs = 1L,
    )

  "NeuronLifecycle.applyAgingAndCollectGc" should "reset active when activation enough" in {
    val s = ChatNeuronState(Vector(neu("a", NeuronZone.Active, time = 3, act = 2)))
    val (next, gc) = NeuronLifecycle.applyAgingAndCollectGc(s, settings)
    gc shouldBe empty
    next.neurons.head.timeCounter shouldBe 0
    next.neurons.head.activationCounter shouldBe 0
    next.neurons.head.zone shouldBe NeuronZone.Active
  }

  it should "demote active when activation low" in {
    val s = ChatNeuronState(Vector(neu("a", NeuronZone.Active, time = 3, act = 1)))
    val (next, gc) = NeuronLifecycle.applyAgingAndCollectGc(s, settings)
    gc shouldBe empty
    next.neurons.head.zone shouldBe NeuronZone.Temporary
  }

  it should "gc temporary when time high" in {
    val s = ChatNeuronState(Vector(neu("t", NeuronZone.Temporary, time = 2, act = 0)))
    val (next, gc) = NeuronLifecycle.applyAgingAndCollectGc(s, settings)
    next.neurons shouldBe empty
    gc.map(_.id) shouldBe Vector("t")
  }

  "NeuronLifecycle.addActive" should "evict oldest active beyond max" in {
    val a = neu("a", NeuronZone.Active, 0, 0).copy(lastActiveAtMs = 1L)
    val b = neu("b", NeuronZone.Active, 0, 0).copy(lastActiveAtMs = 2L)
    val c = Neuron.fresh(Array(1f), "c", Vector.empty, 3L)
    val next = NeuronLifecycle.addActive(ChatNeuronState(Vector(a, b)), c, settings)
    next.neurons.count(_.zone == NeuronZone.Active) shouldBe 2
    next.neurons.find(_.id == "a").get.zone shouldBe NeuronZone.Temporary
  }

  "NeuronLifecycle.formatActiveForPrompt" should "only list active" in {
    val s = ChatNeuronState(
      Vector(
        neu("a", NeuronZone.Active, 0, 0),
        neu("t", NeuronZone.Temporary, 0, 0),
      ),
    )
    val text = NeuronLifecycle.formatActiveForPrompt(s)
    text should include("a")
    text should not include "t："
  }
}
