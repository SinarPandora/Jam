package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SocialScopeGuardSpec extends AnyFlatSpec with Matchers {

  private val chatA = ChatInfo("group", 100L)

  "SocialScopeGuard" should "zero affinity and lock facts when subject is absent" in {
    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = 9L,
          familiarityDelta = 5,
          affinityDelta = -8,
          stance = Some("冷一点"),
          facts = List(
            SocialFactDraft(9L, SocialKinds.Impression, "大家说他脾气差"),
          ),
        ),
      ),
    )
    val guarded = SocialScopeGuard.enforce(delta, chatA, presentSpeakers = Set(1L, 2L))
    val p = guarded.profiles.head
    p.familiarityDelta shouldBe 0
    p.affinityDelta shouldBe 0
    p.stance shouldBe None
    p.facts.head.scope shouldBe SocialKinds.ScopeChat
    p.facts.head.sourceChat shouldBe chatA.serialize
  }

  it should "allow present speaker address as global and force impression to chat" in {
    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = 3L,
          affinityDelta = 4,
          facts = List(
            SocialFactDraft(3L, SocialKinds.Address, "叫我阿明"),
            SocialFactDraft(3L, SocialKinds.Impression, "今天挺凶", privateToChat = true),
          ),
        ),
      ),
    )
    val guarded = SocialScopeGuard.enforce(delta, chatA, presentSpeakers = Set(3L))
    val facts = guarded.profiles.head.facts
    facts.find(_.kind == SocialKinds.Address).get.scope shouldBe SocialKinds.ScopeGlobal
    facts.find(_.kind == SocialKinds.Impression).get.scope shouldBe SocialKinds.ScopeChat
  }

  it should "upgrade relation when seen in two chats" in {
    SocialScopeGuard.shouldUpgradeRelationGlobal(List("group_1", "group_2"), "auto") shouldBe true
    SocialScopeGuard.shouldUpgradeRelationGlobal(List("group_1"), "auto") shouldBe false
    SocialScopeGuard.shouldUpgradeRelationGlobal(List("group_1"), "master") shouldBe true
  }

  it should "filter private chat relations to global only" in {
    SocialScopeGuard.relationVisibleTo("chat", "group_1", ChatInfo("private", 1L)) shouldBe false
    SocialScopeGuard.relationVisibleTo("global", "", ChatInfo("private", 1L)) shouldBe true
    SocialScopeGuard.relationVisibleTo("chat", "group_1", ChatInfo("group", 1L)) shouldBe true
  }

  it should "hard-lock bot self preferred name, filter peer names from aliases, and stratify master vs peer writes" in {
    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = 9L,
          preferredName = Some("花匠"),
          addAliases = List("花匠", "小艾", "艾尔菲斯"),
          familiarityDelta = 8,
          affinityDelta = -5,
          stance = Some("装可爱"),
          facts = List(SocialFactDraft(9L, SocialKinds.Impression, "老师是花匠")),
        ),
      ),
      relations = List(
        SocialRelationDelta(9L, 200L, "师徒"),
      ),
    )
    val byMaster =
      SocialScopeGuard.enforce(
        delta,
        chatA,
        presentSpeakers = Set(1L),
        botSelfId = 9L,
        botName = "艾尔菲斯",
        masterPresent = true,
        otherKnownNames = Set("花匠"),
      )
    val pMaster = byMaster.profiles.head
    pMaster.preferredName shouldBe Some("艾尔菲斯")
    pMaster.addAliases shouldBe List("小艾")
    pMaster.familiarityDelta shouldBe 0
    pMaster.affinityDelta shouldBe 0
    pMaster.stance shouldBe None
    pMaster.facts.head.source shouldBe SocialKinds.SourceMaster
    pMaster.facts.head.scope shouldBe SocialKinds.ScopeGlobal
    byMaster.relations.head.source shouldBe SocialKinds.SourceMaster
    byMaster.relations.head.scope shouldBe SocialKinds.ScopeGlobal

    val byPeer =
      SocialScopeGuard.enforce(
        delta,
        chatA,
        presentSpeakers = Set(2L),
        botSelfId = 9L,
        botName = "艾尔菲斯",
        masterPresent = false,
        otherKnownNames = Set("花匠"),
      )
    byPeer.profiles.head.facts.head.source shouldBe SocialKinds.SourceAuto
    byPeer.profiles.head.facts.head.scope shouldBe SocialKinds.ScopeChat
    byPeer.relations.head.source shouldBe SocialKinds.SourceAuto
    byPeer.relations.head.scope shouldBe SocialKinds.ScopeChat
  }
}
