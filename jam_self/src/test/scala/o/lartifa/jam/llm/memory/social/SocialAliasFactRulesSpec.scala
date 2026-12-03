package o.lartifa.jam.llm.memory.social

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SocialAliasFactRulesSpec extends AnyFlatSpec with Matchers {

  "SocialAliasFactRules" should "treat pure nickname statements as aliases, not memory facts" in {
    SocialAliasFactRules.extractNicknameFromFact("被群友叫色魔的玩梗外号") shouldBe Some("色魔")
    SocialAliasFactRules.extractNicknameFromFact("外号是局哥") shouldBe Some("局哥")
    SocialAliasFactRules.extractNicknameFromFact("色魔是玩梗外号") shouldBe Some("色魔")
    SocialAliasFactRules.isNicknameOnlyFact("被群友叫色魔的玩梗外号") shouldBe true
  }

  it should "keep naming usage rules as memory facts" in {
    val rule =
      "可称呼为局哥、大局；“结局”只在叫名字的语境下指他，讨论游戏结局时是普通词义"
    SocialAliasFactRules.isNicknameOnlyFact(rule) shouldBe false
    SocialAliasFactRules.isNicknameRelatedFact(rule, "结局") shouldBe false
    SocialAliasFactRules.isNicknameRelatedFact("被群友叫色魔的玩梗外号", "色魔") shouldBe true
  }

  it should "split nickname-only drafts into aliases and keep real facts" in {
    val (aliases, kept) = SocialAliasFactRules.partitionFacts(
      List(
        SocialFactDraft(1L, SocialKinds.Impression, "被群友叫色魔的玩梗外号"),
        SocialFactDraft(1L, SocialKinds.Preference, "常拿三国杀玩梗"),
        SocialFactDraft(
          1L,
          SocialKinds.Address,
          "可称呼为局哥、大局；“结局”只在叫名字的语境下指他，讨论游戏结局时是普通词义",
        ),
      ),
    )
    aliases shouldBe List("色魔")
    kept.map(_.content) should contain theSameElementsAs List(
      "常拿三国杀玩梗",
      "可称呼为局哥、大局；“结局”只在叫名字的语境下指他，讨论游戏结局时是普通词义",
    )
  }
}
