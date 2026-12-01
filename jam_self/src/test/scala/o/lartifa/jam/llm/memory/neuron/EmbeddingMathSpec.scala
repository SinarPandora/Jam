package o.lartifa.jam.llm.memory.neuron

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EmbeddingMathSpec extends AnyFlatSpec with Matchers {

  "EmbeddingMath.cosine" should "be 1 for identical vectors" in {
    val v = Array(1f, 0f, 0f)
    EmbeddingMath.cosine(v, v) shouldBe 1.0 +- 1e-6
  }

  it should "be 0 for orthogonal vectors" in {
    EmbeddingMath.cosine(Array(1f, 0f), Array(0f, 1f)) shouldBe 0.0 +- 1e-6
  }

  "EmbeddingMath.bestMatch" should "pick highest cosine" in {
    val a = Neuron.fresh(Array(1f, 0f), "a", Vector.empty, 1L)
    val b = Neuron.fresh(Array(0f, 1f), "b", Vector.empty, 1L)
    val hit = EmbeddingMath.bestMatch(Array(0.9f, 0.1f), List(a, b)).get
    hit._1.topicLabel shouldBe "a"
    hit._2 should be > 0.5
  }
}
