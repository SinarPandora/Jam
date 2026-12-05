package o.lartifa.jam.llm.memory.net_sense

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NetSenseFastDetectorSpec extends AnyFlatSpec with Matchers {

  "NetSenseFastDetector" should "extract short taught definitions without reflect" in {
    val hit = NetSenseFastDetector.extract("绝绝子就是特别好")
    hit.map(_.term) shouldBe Some("绝绝子")
    hit.map(_.meaning) shouldBe Some("特别好")
    hit.map(_.source) shouldBe Some(NetSenseSources.TaughtByUser)
    NetSenseFastDetector.shouldFastLane("绝绝子就是特别好") shouldBe true
    NetSenseFastDetector.shouldReflectFastLane("绝绝子就是特别好") shouldBe false
  }

  it should "trigger reflect fast-lane for long meme explanations" in {
    val text =
      "[CQ:at,qq=1615171198] 极速暗器，这个梗是九姐姐用离谱的 mac 打计算器（jisuanqi），" +
        "结果被奇怪的拆分成了 ji su an qi，从而打出了极速暗器，这个梗经常跟内部火影通道连着用，在笔误的时候可以提到"
    NetSenseFastDetector.extract(text) shouldBe None
    NetSenseFastDetector.shouldReflectFastLane(text) shouldBe true
    NetSenseFastDetector.shouldFastLane(text) shouldBe true

    val withoutAt = "极速暗器这个梗其实是打计算器打错了拆字出来的"
    NetSenseFastDetector.shouldReflectFastLane(withoutAt) shouldBe true
  }

  it should "ignore ordinary @ chats, short queries, and conversational 就是 sentences" in {
    NetSenseFastDetector.shouldFastLane("今天天气真好") shouldBe false
    NetSenseFastDetector.shouldFastLane("[CQ:at,qq=1615171198] 帮我看看今天中午吃什么比较合适呀") shouldBe false
    NetSenseFastDetector.shouldReflectFastLane("什么梗") shouldBe false
    NetSenseFastDetector.shouldFastLane("这就是我们这个群的特点") shouldBe false
    NetSenseFastDetector.shouldFastLane("我觉得就是普通的花香！") shouldBe false
    NetSenseFastDetector.shouldFastLane("我的第一盆植物其实就是球兰") shouldBe false
  }

  it should "support extra configured reflect signals" in {
    NetSenseFastDetector.shouldReflectFastLane(
      "给你科普一下这个群内典故的来龙去脉",
      extraSignals = List("科普一下"),
    ) shouldBe true
  }
}
