package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.ChatFallbackService.ImmediateKind
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BusyAckLogicSpec extends AnyFlatSpec with Matchers {

  private val settings = GateSettings()

  "BusyAckLogic" should "match 怎么不说话 phrases" in {
    BusyAckLogic.matchesBusyPhrase("艾尔菲斯你怎么不说话", settings) shouldBe true
    BusyAckLogic.matchesBusyPhrase("你为什么不说话啊", settings) shouldBe true
    BusyAckLogic.matchesBusyPhrase("今天天气不错", settings) shouldBe false
  }

  it should "require addressing her; reject third-person only" in {
    BusyAckLogic.isAddressedToHer(ImmediateKind.Direct, "怎么不说话") shouldBe true
    BusyAckLogic.isAddressedToHer(ImmediateKind.None, "你怎么不说话") shouldBe true
    BusyAckLogic.isAddressedToHer(ImmediateKind.None, "他怎么不说话") shouldBe false
    BusyAckLogic.isAddressedToHer(ImmediateKind.None, "她怎么不说话呀") shouldBe false
    BusyAckLogic.isAddressedToHer(ImmediateKind.NameOnly, "听说艾尔菲斯怎么不说话") shouldBe false
  }

  it should "combine phrase + address for shouldBusyAck" in {
    BusyAckLogic.shouldBusyAck(ImmediateKind.Direct, "怎么不说话", settings) shouldBe true
    BusyAckLogic.shouldBusyAck(ImmediateKind.None, "你怎么不说话", settings) shouldBe true
    BusyAckLogic.shouldBusyAck(ImmediateKind.None, "他怎么不说话", settings) shouldBe false
    BusyAckLogic.shouldBusyAck(ImmediateKind.Direct, "回来聊聊", settings) shouldBe false
  }

  it should "default ack copy" in {
    BusyAckLogic.DefaultAck shouldBe "我在忙呢"
    BusyAckLogic.ackText(settings) shouldBe "我在忙呢"
    BusyAckLogic.ackText(settings.copy(busyAckText = "忙着呢")) shouldBe "忙着呢"
  }
}
