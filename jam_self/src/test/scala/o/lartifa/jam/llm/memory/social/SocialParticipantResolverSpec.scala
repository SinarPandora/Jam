package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{MessageRecord, SocialProfileRecord}
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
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

  "SocialFastDetector" should "detect address preference and forget intents" in {
    SocialFastDetector.shouldFastLane("以后叫我葱葱") shouldBe true
    SocialFastDetector.shouldFastLane("我不吃香菜") shouldBe true
    SocialFastDetector.shouldFastLane("忘掉刚才那句") shouldBe true
    SocialFastDetector.shouldFastLane("今天天气不错") shouldBe false
  }
}
