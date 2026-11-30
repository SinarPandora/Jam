package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmWebSearchGateSpec extends AnyFlatSpec with Matchers {

  "LlmWebSearchGate.parsePersisted" should "treat common truthy tokens as on" in {
    LlmWebSearchGate.parsePersisted("true") shouldBe true
    LlmWebSearchGate.parsePersisted("1") shouldBe true
    LlmWebSearchGate.parsePersisted("ON") shouldBe true
    LlmWebSearchGate.parsePersisted(" yes ") shouldBe true
    LlmWebSearchGate.parsePersisted("开") shouldBe true
  }

  it should "default everything else to off" in {
    LlmWebSearchGate.parsePersisted("") shouldBe false
    LlmWebSearchGate.parsePersisted("false") shouldBe false
    LlmWebSearchGate.parsePersisted("0") shouldBe false
    LlmWebSearchGate.parsePersisted("关") shouldBe false
  }
}
