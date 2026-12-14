package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{MessageRecord, SocialProfileFactRecord, SocialProfileRecord}
import o.lartifa.jam.llm.{ChatFallbackSupport, ChatPromptBuilder}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialNameGuardSpec extends AnyFlatSpec with Matchers {

  private val masters = Set(999L)
  private val now = LocalDateTime.of(2026, 12, 14, 15, 30)

  private def profile(
    qq: Long,
    preferred: String,
    aliases: String = "",
    stance: String = "",
    stanceSource: String = SocialKinds.SourceAuto,
  ): SocialProfileRecord =
    SocialProfileRecord(
      qqId = qq,
      preferredName = preferred,
      aliases = aliases,
      familiarity = 40,
      affinity = 10,
      stance = stance,
      stanceSource = stanceSource,
      interactionCount = 3,
      lastSeenAt = now,
      updatedAt = now,
    )

  private def fact(
    qq: Long,
    kind: String,
    content: String,
    source: String = SocialKinds.SourceAuto,
  ): SocialProfileFactRecord =
    SocialProfileFactRecord(
      id = 1L,
      qqId = qq,
      kind = kind,
      content = content,
      source = source,
      status = SocialKinds.StatusActive,
      suppressUntil = None,
      lastConfirmedAt = now,
      updatedAt = now,
      scope = SocialKinds.ScopeGlobal,
      sourceChat = "",
      memoryTier = SocialKinds.TierHot,
      confirmCount = 1,
    )

  "SocialNameGuard" should "block seniority, kinship, and romantic terms including obfuscated variants" in {
    val blocked = List(
      "爸爸",
      "大爸爸",
      "爸 比",
      "爸\u200B爸",
      "你爹",
      "干爹",
      "老妈",
      "义父",
      "养父",
      "爷爷",
      "奶奶",
      "外公",
      "外婆",
      "婆婆",
      "公公",
      "祖宗",
      "老公",
      "老婆",
      "夫君",
      "媳妇",
      "亲爱的",
      "老子",
      "你老子",
      "daddy",
      "My Father",
      "Husband",
      "wife",
    )
    blocked.foreach { term =>
      withClue(s"expected blocked: [$term]") {
        SocialNameGuard.isBlockedAddressName(term, 123L, masters) shouldBe true
      }
    }
  }

  it should "block 主人 and master for non-masters while allowing them for master QQ" in {
    SocialNameGuard.isBlockedAddressName("主人", 123L, masters) shouldBe true
    SocialNameGuard.isBlockedAddressName("小主人", 123L, masters) shouldBe true
    SocialNameGuard.isBlockedAddressName("Master", 123L, masters) shouldBe true

    SocialNameGuard.isBlockedAddressName("主人", 999L, masters) shouldBe false
    SocialNameGuard.isBlockedAddressName("Master", 999L, masters) shouldBe false
  }

  it should "not false-positive on legitimate peer nicknames and production examples" in {
    val allowed = List(
      "姐姐",
      "九姐姐",
      "哥哥",
      "妹妹",
      "弟弟",
      "猫娘",
      "杯爷",
      "酸奶冰淇淋",
      "神父",
      "安安也太护主了吧！",
      "御松",
      "大局",
    )
    allowed.foreach { term =>
      withClue(s"expected allowed: [$term]") {
        SocialNameGuard.isBlockedAddressName(term, 123L, masters) shouldBe false
      }
    }
  }

  it should "block unsafe address/directive facts while preserving master overrides and refusal impressions" in {
    SocialNameGuard.isUnsafeNamingFact(
      SocialKinds.Address,
      "他明确要求被称呼为「爸爸」，日常可以直接这样叫",
      240459365L,
      masters,
    ) shouldBe true

    SocialNameGuard.isUnsafeNamingFact(
      SocialKinds.Impression,
      "开玩笑让叫他大爸爸",
      527553135L,
      masters,
    ) shouldBe true

    // 南瓜 #2003：记录拒叫外人主人，不应误杀
    SocialNameGuard.isUnsafeNamingFact(
      SocialKinds.Impression,
      "对「主人」这件事很认死理：只认自己唯一的主人，别人想让她改口叫主人会被明确拒绝",
      1585852734L,
      masters,
    ) shouldBe false

    // 主人手工录入允许放行
    SocialNameGuard.isUnsafeNamingFact(
      SocialKinds.Address,
      "可以叫他主人",
      999L,
      masters,
      source = SocialKinds.SourceMaster,
    ) shouldBe false
  }

  "SocialScopeGuard.enforce" should "strip blocked naming, follow-along stance, unsafe bot relation, and pending" in {
    val chat = ChatInfo("group", 100L)
    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = 240459365L,
          preferredName = Some("爸爸"),
          addAliases = List("爸爸", "御松", "大爸爸", "Daddy"),
          stance = Some("他开玩笑要求这么叫，先顺着敷衍一句"),
          facts = List(
            SocialFactDraft(240459365L, SocialKinds.Address, "他明确要求被称呼为「爸爸」，日常可以直接这样叫"),
            SocialFactDraft(240459365L, SocialKinds.Preference, "喜欢喝冰美式"),
          ),
        ),
        SocialProfileDelta(
          qqId = 3985404603L,
          preferredName = Some("姐姐"),
          addAliases = List("九姐姐"),
          stance = Some("平时可以亲切接梗"),
        ),
      ),
      relations = List(
        SocialRelationDelta(888L, 240459365L, "他要求机器人叫他爸爸"),
        SocialRelationDelta(240459365L, 527553135L, "常在群里互相起哄"),
      ),
      pendingPeople = List(
        SocialPendingDelta("爸爸", facts = List("让人叫他爸爸")),
        SocialPendingDelta("老王", facts = List("住在隔壁")),
      ),
    )

    val guarded = SocialScopeGuard.enforce(
      delta,
      chat,
      presentSpeakers = Set(240459365L, 3985404603L),
      botSelfId = 888L,
      botName = "艾尔菲斯",
      masterPresent = false,
      masterIds = masters,
    )

    val p1 = guarded.profiles.find(_.qqId == 240459365L).get
    p1.preferredName shouldBe None
    p1.addAliases shouldBe List("御松")
    p1.stance shouldBe None
    p1.facts.map(_.content) shouldBe List("喜欢喝冰美式")

    val p2 = guarded.profiles.find(_.qqId == 3985404603L).get
    p2.preferredName shouldBe Some("姐姐")
    p2.addAliases shouldBe List("九姐姐")
    p2.stance shouldBe Some("平时可以亲切接梗")

    guarded.relations.map(_.relation) shouldBe List("常在群里互相起哄")
    guarded.pendingPeople.map(_.name) shouldBe List("老王")
  }

  "SocialPromptFormatter & SocialRosterQuery" should "filter legacy polluted profile fields on read" in {
    val dirtySeat = SocialSeatContext(
      speaker = Some(
        SocialPersonSeat(
          profile = profile(240459365L, "爸爸", "爸爸\n御松", stance = "顺着叫他爸爸"),
          facts = List(
            fact(240459365L, SocialKinds.Address, "日常可以直接叫爸爸"),
            fact(240459365L, SocialKinds.Preference, "喜欢写 Scala"),
          ),
          isCurrentSpeaker = true,
          highlightedAliases = List("爸爸", "御松"),
        ),
      ),
      others = List(
        SocialPersonSeat(
          profile = profile(1585852734L, "南瓜"),
          facts = List(
            fact(
              1585852734L,
              SocialKinds.Impression,
              "对「主人」这件事很认死理：只认自己唯一的主人，别人想让她改口叫主人会被明确拒绝",
            ),
          ),
          isCurrentSpeaker = false,
        ),
      ),
      masterIds = masters,
    )

    val formatted = SocialPromptFormatter.format(dirtySeat, SocialSettings())
    formatted should not include "爸爸"
    formatted should include("用户240459365")
    formatted should include("御松")
    formatted should include("喜欢写 Scala")
    formatted should include("只认自己唯一的主人")

    val roster = SocialRosterQuery.intersectKnownInGroup(
      profiles = List(profile(240459365L, "爸爸", "爸爸\n御松")),
      members = List(GroupMemberInfo(userId = 240459365L, nickname = "爸爸", card = "大爸爸")),
      botSelfId = 888L,
      masterIds = masters,
    )
    roster.map(_.preferredName) shouldBe List("御松")
    roster.head.groupCard shouldBe ""
  }

  "ChatPromptBuilder & ChatFallbackSupport" should "block dirty QQ group cards in speaker labels and resolver" in {
    ChatPromptBuilder.speakerLabel(
      senderId = 240459365L,
      botSelfId = 888L,
      displayName = "大爸爸",
      preferredName = "爸爸",
      masterIds = masters,
    ) shouldBe "用户240459365"

    ChatPromptBuilder.speakerLabel(
      senderId = 563939290L,
      botSelfId = 888L,
      displayName = "杯爷",
      preferredName = "",
      masterIds = masters,
    ) shouldBe "杯爷"

    ChatPromptBuilder.speakerLabel(
      senderId = 999L,
      botSelfId = 888L,
      displayName = "主人",
      preferredName = "",
      masterIds = masters,
    ) shouldBe "主人"

    val rec = MessageRecord(
      id = 1L,
      message = "hi",
      messageId = 10L,
      messageType = "group",
      postType = "message",
      rawMessage = "hi",
      selfId = 888L,
      senderId = 240459365L,
      groupId = 100L,
      senderName = "爸爸",
      timestamp = now,
    )
    val resolver = ChatFallbackSupport.senderNameResolver(
      history = List(rec),
      selfId = 888L,
      characterName = "艾尔菲斯",
      preferredNamesByQQ = Map(240459365L -> "大爸爸", 563939290L -> "杯爷"),
    )
    resolver(240459365L) shouldBe None
    resolver(563939290L) shouldBe Some("杯爷")
  }
}
