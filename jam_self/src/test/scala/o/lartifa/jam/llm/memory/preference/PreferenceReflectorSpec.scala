package o.lartifa.jam.llm.memory.preference

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PreferenceReflectorSpec extends AnyFlatSpec with Matchers {

  "PreferenceReflector" should "parse deltas with step clamp and sanitize reason" in {
    val raw =
      """{"items":[{"topic":"抹茶拿铁","valence_delta":40,"engagement_delta":30,
        |"reason":"听用户123456安利后觉得不错 [CQ:at,qq=1]","keywords":["抹茶"]}]}""".stripMargin
    val parsed = PreferenceReflector.parseDelta(raw, PreferenceSettings(maxValenceStep = 12, maxEngagementStep = 10))
    parsed shouldBe defined
    val item = parsed.get.items.head
    item.topic shouldBe "抹茶拿铁"
    item.valenceDelta shouldBe 12
    item.engagementDelta shouldBe 10
    item.reason should not include "123456"
    item.reason should not include "CQ"
  }

  it should "map axes into four stances for dynamic flip" in {
    PreferenceStance.fromAxes(-40, 60) shouldBe PreferenceStance.Dislike
    PreferenceStance.fromAxes(-4, 40) shouldBe PreferenceStance.Bored
    PreferenceStance.fromAxes(22, 40) shouldBe PreferenceStance.Curious
    PreferenceStance.fromAxes(50, 20) shouldBe PreferenceStance.Love
  }
}
