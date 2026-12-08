package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LLMThinkGateSpec extends AnyFlatSpec with Matchers {

  "LLMThinkGate.parsePersisted" should "treat common truthy tokens as on" in {
    LLMThinkGate.parsePersisted("true") shouldBe true
    LLMThinkGate.parsePersisted("1") shouldBe true
    LLMThinkGate.parsePersisted("ON") shouldBe true
    LLMThinkGate.parsePersisted(" yes ") shouldBe true
    LLMThinkGate.parsePersisted("开") shouldBe true
  }

  it should "treat other values as off" in {
    LLMThinkGate.parsePersisted("") shouldBe false
    LLMThinkGate.parsePersisted("false") shouldBe false
    LLMThinkGate.parsePersisted("0") shouldBe false
    LLMThinkGate.parsePersisted("关") shouldBe false
  }
}
