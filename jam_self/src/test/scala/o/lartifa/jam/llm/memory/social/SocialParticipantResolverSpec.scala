package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{MessageRecord, SocialProfileRecord}
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.{GroupMemberInfo, OutboundGateway}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialParticipantResolverSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 3, 12, 0)

  private def profile(qq: Long, name: String, aliases: String*): SocialProfileRecord =
    SocialProfileRecord(
      qqId = qq,
      preferredName = name,
      aliases = SocialAliasCodec.encode(aliases),
      familiarity = 20,
      affinity = 0,
      stance = "",
      stanceSource = "auto",
      interactionCount = 1,
      lastSeenAt = now,
      updatedAt = now,
    )

  private def msg(
    id: Long,
    text: String,
    sender: Long,
    selfId: Long = 9L,
  ): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = selfId,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 1L,
      sender = SenderInfo(sender, nickname = Some(s"用户$sender")),
      outbound = null.asInstanceOf[OutboundGateway],
    )

  private def record(id: Long, text: String, sender: Long): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = id,
      messageType = "group",
      senderId = sender,
      selfId = 9L,
      groupId = 1L,
      senderName = s"用户$sender",
      timestamp = now,
    )

  "SocialParticipantResolver" should "prefer current speaker then at/reply/alias then recent talkers" in {
    val profiles = Seq(
      profile(201L, "真葱", "葱葱"),
      profile(202L, "花匠"),
      profile(203L, "⑨姐"),
    )
    val history = Seq(
      record(10L, "昨天那事", 202L),
      record(11L, "真葱你看", 203L),
      record(12L, "被引用的话", 201L),
    )
    val event = msg(20L, "[CQ:reply,id=12][CQ:at,qq=203] 早上好", sender = 100L)
    val resolved = SocialParticipantResolver.resolve(
      event = event,
      currentText = event.message,
      history = history,
      profiles = profiles,
      maxRelated = 3,
    )
    resolved.speakerId shouldBe 100L
    resolved.relatedIds.head shouldBe 203L // at
    resolved.relatedIds should contain(201L) // reply target
    resolved.relatedIds should not contain 9L
    resolved.relatedIds should not contain 100L
  }

  it should "still resolve reply target from event.message after currentText is expanded and support at with name" in {
    val history = Seq(
      record(12L, "被引用的话", 201L),
    )
    val event = msg(21L, "[CQ:reply,id=12][CQ:at,qq=203,name=⑨姐] 同感", sender = 100L)
    val expandedCurrentText = "[引用]真葱：被引用的话[CQ:at,qq=203,name=⑨姐] 同感"
    val resolved = SocialParticipantResolver.resolve(
      event = event,
      currentText = expandedCurrentText,
      history = history,
      profiles = Nil,
      maxRelated = 3,
    )
    resolved.relatedIds should contain(203L)
    resolved.relatedIds should contain(201L)
  }

  it should "match multi-char aliases and avoid single-char collisions inside words" in {
    SocialParticipantResolver.aliasHitInText("真葱来了", "真葱") shouldBe true
    SocialParticipantResolver.aliasHitInText("大家好", "好") shouldBe false
    SocialParticipantResolver.aliasHitInText("好", "好") shouldBe true
  }

  it should "extract mention-frame names including single-char" in {
    SocialParticipantResolver.extractMentionQueryNames("认识习吗") shouldBe List("习")
    SocialParticipantResolver.extractMentionQueryNames("习是谁") shouldBe List("习")
    SocialParticipantResolver.extractMentionQueryNames("你知道神父吗") shouldBe List("神父")
    SocialParticipantResolver.extractMentionQueryNames("今天天气不错") shouldBe Nil
  }

  it should "exact-match single-char alias from mention frame and seat that person first" in {
    val profiles = Seq(
      profile(814664044L, "神父", "习"),
      profile(202L, "花匠"),
    )
    val event = msg(30L, "认识习吗", sender = 100L)
    val resolved = SocialParticipantResolver.resolve(
      event = event,
      currentText = "认识习吗",
      history = Seq(record(1L, "闲聊", 202L)),
      profiles = profiles,
      maxRelated = 3,
    )
    resolved.relatedIds.head shouldBe 814664044L
    resolved.matchedAliasesByQQ.get(814664044L) shouldBe Some(List("习"))
    // 「大家好」仍不得靠子串误撞单字「好」
    SocialParticipantResolver
      .resolve(
        event = msg(31L, "大家好", sender = 100L),
        currentText = "大家好",
        history = Nil,
        profiles = Seq(profile(888L, "某人", "好")),
        maxRelated = 3,
      )
      .relatedIds shouldBe empty
  }

  it should "skip ambiguous exact alias when two people share the same nickname" in {
    val profiles = Seq(
      profile(301L, "甲", "习"),
      profile(302L, "乙", "习"),
    )
    val resolved = SocialParticipantResolver.resolve(
      event = msg(32L, "认识习吗", sender = 100L),
      currentText = "认识习吗",
      history = Nil,
      profiles = profiles,
      maxRelated = 3,
    )
    resolved.relatedIds should not contain 301L
    resolved.relatedIds should not contain 302L
    resolved.matchedAliasesByQQ shouldBe empty
  }

  "SocialFastDetector" should "detect address preference and forget intents" in {
    SocialFastDetector.shouldFastLane("以后叫我葱葱") shouldBe true
    SocialFastDetector.shouldFastLane("我不吃香菜") shouldBe true
    SocialFastDetector.shouldFastLane("忘掉刚才那句") shouldBe true
    SocialFastDetector.shouldFastLane("今天天气不错") shouldBe false
  }

  "SocialParticipantResolver.matchGroupMembers" should "match unique card/nickname and skip duplicates or 1-char names" in {
    val members = Seq(
      GroupMemberInfo(userId = 301L, nickname = "青岚", card = "画师青岚"),
      GroupMemberInfo(userId = 302L, nickname = "小明", card = ""),
      GroupMemberInfo(userId = 303L, nickname = "小明", card = ""),
      GroupMemberInfo(userId = 304L, nickname = "花", card = ""),
    )
    val matched = SocialParticipantResolver.matchGroupMembers(
      texts = Seq("介绍下青岚和小明还有花"),
      members = members,
    )
    matched.map(_.userId) shouldBe List(301L)
  }

  "SocialParticipantResolver.extractSelfIntroNames" should "extract self-intro names cleanly" in {
    SocialParticipantResolver.extractSelfIntroNames("大家好，我是阿明，以后叫我大猫就行") shouldBe
      List("阿明", "大猫")
  }
}
