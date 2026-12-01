package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmThinkGateSpec extends AnyFlatSpec with Matchers {

  "LlmThinkGate.parsePersisted" should "treat common truthy tokens as on" in {
    LlmThinkGate.parsePersisted("true") shouldBe true
    LlmThinkGate.parsePersisted("1") shouldBe true
    LlmThinkGate.parsePersisted("ON") shouldBe true
    LlmThinkGate.parsePersisted(" yes ") shouldBe true
    LlmThinkGate.parsePersisted("开") shouldBe true
  }

  it should "treat other values as off" in {
    LlmThinkGate.parsePersisted("") shouldBe false
    LlmThinkGate.parsePersisted("false") shouldBe false
    LlmThinkGate.parsePersisted("0") shouldBe false
    LlmThinkGate.parsePersisted("关") shouldBe false
  }
}
