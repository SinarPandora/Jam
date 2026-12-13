package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileRecord
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialPraiseIntentSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 13, 21, 0)

  "SocialPraiseIntent.isPraiseRequest" should "detect praise and evaluation asks while ignoring negations" in {
    SocialPraiseIntent.isPraiseRequest("艾尔菲斯，那你夸 @⑨姐 一句") shouldBe true
    SocialPraiseIntent.isPraiseRequest("夸夸习子") shouldBe true
    SocialPraiseIntent.isPraiseRequest("吹一波花匠") shouldBe true
    SocialPraiseIntent.isPraiseRequest("你觉得⑨姐怎么样") shouldBe true
    SocialPraiseIntent.isPraiseRequest("评价一下神父") shouldBe true
    SocialPraiseIntent.isPraiseRequest("夸我一句嘛") shouldBe true

    SocialPraiseIntent.isPraiseRequest("别夸他了") shouldBe false
    SocialPraiseIntent.isPraiseRequest("不要嘴甜") shouldBe false
    SocialPraiseIntent.isPraiseRequest("今天晚上吃什么") shouldBe false
  }

  "SocialPraiseIntent.isSelfPraise" should "distinguish asking praise for speaker itself" in {
    SocialPraiseIntent.isSelfPraise("夸夸我") shouldBe true
    SocialPraiseIntent.isSelfPraise("评价一下我") shouldBe true
    SocialPraiseIntent.isSelfPraise("夸夸⑨姐") shouldBe false
  }

  "SocialPraiseIntent.extractPraiseTargets" should "extract named targets and ignore pronouns" in {
    SocialPraiseIntent.extractPraiseTargets("夸夸习") shouldBe List("习")
    SocialPraiseIntent.extractPraiseTargets("夸一下神父") shouldBe List("神父")
    SocialPraiseIntent.extractPraiseTargets("你觉得⑨姐怎么样") shouldBe List("⑨姐")
    SocialPraiseIntent.extractPraiseTargets("夸我一句") shouldBe empty
  }

  "SocialParticipantResolver.resolve" should "seat single-character alias mentioned in praise query" in {
    val profiles = Seq(
      SocialProfileRecord(
        qqId = 814664044L,
        preferredName = "习子",
        aliases = SocialAliasCodec.encode(List("习", "神父")),
        familiarity = 50,
        affinity = 10,
        stance = "",
        stanceSource = "auto",
        interactionCount = 5,
        lastSeenAt = now,
        updatedAt = now,
      ),
    )
    val event = GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = 99L,
      senderId = 100L,
      selfId = 9L,
      time = 1L,
      message = "艾尔菲斯夸夸习",
      rawMessage = "艾尔菲斯夸夸习",
      font = 0L,
      subType = None,
      groupId = 1L,
      sender = SenderInfo(100L, nickname = Some("喵君")),
      outbound = null.asInstanceOf[OutboundGateway],
    )
    val resolved = SocialParticipantResolver.resolve(
      event = event,
      currentText = event.message,
      history = Nil,
      profiles = profiles,
      maxRelated = 3,
    )
    resolved.relatedIds shouldBe List(814664044L)
    resolved.matchedAliasesByQQ.get(814664044L) shouldBe Some(List("习"))
  }
}
