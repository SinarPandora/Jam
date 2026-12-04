package o.lartifa.jam.llm.memory.net_sense

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NetSenseFastDetectorSpec extends AnyFlatSpec with Matchers {

  "NetSenseFastDetector" should "extract short taught definitions" in {
    val hit = NetSenseFastDetector.extract("绝绝子就是特别好")
    hit.map(_.term) shouldBe Some("绝绝子")
    hit.map(_.meaning) shouldBe Some("特别好")
    hit.map(_.source) shouldBe Some(NetSenseSources.TaughtByUser)
    NetSenseFastDetector.shouldFastLane("绝绝子就是特别好") shouldBe true
  }

  it should "ignore ordinary chat lines" in {
    NetSenseFastDetector.extract("今天天气真好") shouldBe None
    NetSenseFastDetector.shouldFastLane("今天天气真好") shouldBe false
  }
}
