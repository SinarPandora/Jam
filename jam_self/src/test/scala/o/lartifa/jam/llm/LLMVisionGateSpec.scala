package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LLMVisionGateSpec extends AnyFlatSpec with Matchers {

  "LLMVisionGate.parsePersisted" should "treat common truthy tokens as on" in {
    LLMVisionGate.parsePersisted("true") shouldBe true
    LLMVisionGate.parsePersisted("1") shouldBe true
    LLMVisionGate.parsePersisted("ON") shouldBe true
    LLMVisionGate.parsePersisted(" yes ") shouldBe true
    LLMVisionGate.parsePersisted("开") shouldBe true
  }

  it should "treat other values as off" in {
    LLMVisionGate.parsePersisted("") shouldBe false
    LLMVisionGate.parsePersisted("false") shouldBe false
    LLMVisionGate.parsePersisted("0") shouldBe false
    LLMVisionGate.parsePersisted("关") shouldBe false
  }
}
