package o.lartifa.jam.llm.memory.social

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SocialReflectorSpec extends AnyFlatSpec with Matchers {

  private val settings = SocialSettings(maxFamiliarityStep = 8, maxAffinityStep = 10)

  "SocialReflector.parseDelta" should "parse profiles and relations with step clamps" in {
    val raw =
      """{
        |  "profiles":[
        |    {
        |      "qq_id": 101,
        |      "preferred_name": "真葱",
        |      "add_aliases": ["葱葱"],
        |      "familiarity_delta": 99,
        |      "affinity_delta": -40,
        |      "stance": "常互损的老熟人",
        |      "facts":[{"kind":"preference","content":"喜欢猫"}]
        |    }
        |  ],
        |  "relations":[{"user_a":101,"user_b":202,"relation":"常一起聊游戏"}]
        |}""".stripMargin
    val delta = SocialReflector.parseDelta(raw, settings, allowedQqIds = Set(101L, 202L)).get
    delta.profiles should have size 1
    val p = delta.profiles.head
    p.qqId shouldBe 101L
    p.preferredName shouldBe Some("真葱")
    p.addAliases shouldBe List("葱葱")
    p.familiarityDelta shouldBe 8
    p.affinityDelta shouldBe -10
    p.stance shouldBe Some("常互损的老熟人")
    p.facts.map(_.content) shouldBe List("喜欢猫")
    delta.relations should have size 1
    delta.relations.head.relation shouldBe "常一起聊游戏"
  }

  it should "drop bot-global master/admin misattribution facts" in {
    val raw =
      """{"profiles":[{"qq_id":101,"facts":[{"kind":"address","content":"他是你的主人"}]}],"relations":[]}"""
    val delta = SocialReflector.parseDelta(raw, settings, allowedQqIds = Set(101L)).get
    delta.profiles.head.facts shouldBe empty
  }

  it should "return None on illegal payload" in {
    SocialReflector.parseDelta("不是 json", settings) shouldBe None
    SocialReflector.parseDelta("""[{"op":"create"}]""", settings) shouldBe None
  }

  it should "accept empty incremental object" in {
    SocialReflector.parseDelta("""{"profiles":[],"relations":[]}""", settings) shouldBe
      Some(SocialDelta())
  }

  it should "filter qq ids outside allowed set" in {
    val raw =
      """{"profiles":[{"qq_id":999,"familiarity_delta":1}],"relations":[{"user_a":999,"user_b":101,"relation":"x"}]}"""
    val delta = SocialReflector.parseDelta(raw, settings, allowedQqIds = Set(101L)).get
    delta.profiles shouldBe empty
    delta.relations shouldBe empty
  }
}
