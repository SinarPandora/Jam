package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmVisionGateSpec extends AnyFlatSpec with Matchers {

  "LlmVisionGate.parsePersisted" should "treat common truthy tokens as on" in {
    LlmVisionGate.parsePersisted("true") shouldBe true
    LlmVisionGate.parsePersisted("1") shouldBe true
    LlmVisionGate.parsePersisted("ON") shouldBe true
    LlmVisionGate.parsePersisted(" yes ") shouldBe true
    LlmVisionGate.parsePersisted("开") shouldBe true
  }

  it should "treat other values as off" in {
    LlmVisionGate.parsePersisted("") shouldBe false
    LlmVisionGate.parsePersisted("false") shouldBe false
    LlmVisionGate.parsePersisted("0") shouldBe false
    LlmVisionGate.parsePersisted("关") shouldBe false
  }
}
