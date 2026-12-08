package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LLMWebSearchGateSpec extends AnyFlatSpec with Matchers {

  "LLMWebSearchGate.parsePersisted" should "treat common truthy tokens as on" in {
    LLMWebSearchGate.parsePersisted("true") shouldBe true
    LLMWebSearchGate.parsePersisted("1") shouldBe true
    LLMWebSearchGate.parsePersisted("ON") shouldBe true
    LLMWebSearchGate.parsePersisted(" yes ") shouldBe true
    LLMWebSearchGate.parsePersisted("开") shouldBe true
  }

  it should "default everything else to off" in {
    LLMWebSearchGate.parsePersisted("") shouldBe false
    LLMWebSearchGate.parsePersisted("false") shouldBe false
    LLMWebSearchGate.parsePersisted("0") shouldBe false
    LLMWebSearchGate.parsePersisted("关") shouldBe false
  }
}
