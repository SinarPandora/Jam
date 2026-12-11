package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.{GroupMessage, PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicReference

class GroupEchoFollowSpec extends AnyFlatSpec with Matchers {

  private val noopOut: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  private def record(id: Long, text: String, sender: Long, messageId: Long = 1L): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      timestamp = LocalDateTime.now(),
    )

  private def group(text: String, sender: Long = 3L, messageId: Long = 100L): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 88L,
      sender = SenderInfo(sender),
      outbound = noopOut,
    )

  private def cfg(
    enabled: Boolean = true,
    maxChars: Int = 40,
    minHumans: Int = 2,
  ): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk",
      model = "m",
      persona = "p",
      contextSize = 4,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = false,

      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.3,

      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",







      autoDream = false,
      dreamContextSize = 12,
      echoFollowEnabled = enabled,
      echoFollowMaxChars = maxChars,
      echoFollowMinHumans = minHumans,
    )

  "GroupEchoFollow.detect" should "require at least two different humans with the same text" in {
    val hist = Seq(
      record(3, "哈哈哈", sender = 2L, messageId = 3L),
      record(2, "哈哈哈", sender = 1L, messageId = 2L),
      record(1, "别的", sender = 1L, messageId = 1L),
    )
    val Some((hit, botAlready)) = GroupEchoFollow.detect(hist, "哈哈哈", selfId = 9L)
    hit.humanSenderIds shouldBe Set(1L, 2L)
    botAlready shouldBe false
  }

  it should "not fire for a single human repeating" in {
    val hist = Seq(
      record(2, "哈哈哈", sender = 1L, messageId = 2L),
      record(1, "哈哈哈", sender = 1L, messageId = 1L),
    )
    GroupEchoFollow.detect(hist, "哈哈哈", selfId = 9L) shouldBe None
  }

  it should "mark when the bot already followed in the same streak" in {
    val hist = Seq(
      record(4, "哈哈哈", sender = 3L, messageId = 4L),
      record(3, "哈哈哈", sender = 9L, messageId = 3L),
      record(2, "哈哈哈", sender = 2L, messageId = 2L),
      record(1, "哈哈哈", sender = 1L, messageId = 1L),
    )
    val Some((_, botAlready)) = GroupEchoFollow.detect(hist, "哈哈哈", selfId = 9L)
    botAlready shouldBe true
  }

  it should "allow a new streak after other text broke the old one" in {
    val hist = Seq(
      record(5, "哈哈哈", sender = 4L, messageId = 5L),
      record(4, "哈哈哈", sender = 3L, messageId = 4L),
      record(3, "岔开了", sender = 2L, messageId = 3L),
      record(2, "哈哈哈", sender = 9L, messageId = 2L),
      record(1, "哈哈哈", sender = 1L, messageId = 1L),
    )
    val Some((hit, botAlready)) = GroupEchoFollow.detect(hist, "哈哈哈", selfId = 9L)
    hit.humanSenderIds shouldBe Set(3L, 4L)
    botAlready shouldBe false
  }

  "GroupEchoFollow.passesHardFilter" should "accept short plain text" in {
    GroupEchoFollow.passesHardFilter("哈哈哈", 40) shouldBe true
    GroupEchoFollow.passesHardFilter("好", 40) shouldBe true
  }

  it should "reject CQ, at-all, newlines and overlong text" in {
    GroupEchoFollow.passesHardFilter("[CQ:image,file=a.jpg]", 40) shouldBe false
    GroupEchoFollow.passesHardFilter("@全体成员集合", 40) shouldBe false
    GroupEchoFollow.passesHardFilter("一行\n两行", 40) shouldBe false
    GroupEchoFollow.passesHardFilter("字" * 41, 40) shouldBe false
    GroupEchoFollow.passesHardFilter("   ", 40) shouldBe false
  }

  "GroupEchoFollow.parse" should "read 跟 and 不跟" in {
    GroupEchoFollow.parse("跟") shouldBe Some(GroupEchoFollow.Verdict.Follow)
    GroupEchoFollow.parse("不跟") shouldBe Some(GroupEchoFollow.Verdict.Skip)
    GroupEchoFollow.parse("别跟了") shouldBe Some(GroupEchoFollow.Verdict.Skip)
    GroupEchoFollow.parse("嗯") shouldBe None
  }

  "GroupEchoFollow.classify" should "return Right for a clean multi-human streak" in {
    val hist = Seq(
      record(2, "冲", sender = 2L, messageId = 2L),
      record(1, "冲", sender = 1L, messageId = 1L),
    )
    GroupEchoFollow.classify(group("冲", sender = 2L), hist, "冲", cfg()) shouldBe
      Some(Right(GroupEchoFollow.Hit("冲", Set(1L, 2L))))
  }

  it should "silent when hard filter fails on an echo streak" in {
    val text = "[CQ:at,qq=123] 冲"
    val hist = Seq(
      record(2, text, sender = 2L, messageId = 2L),
      record(1, text, sender = 1L, messageId = 1L),
    )
    GroupEchoFollow.classify(group(text, sender = 2L), hist, text, cfg()) shouldBe Some(Left(()))
  }

  it should "silent when bot already followed the streak" in {
    val hist = Seq(
      record(3, "冲", sender = 3L, messageId = 3L),
      record(2, "冲", sender = 9L, messageId = 2L),
      record(1, "冲", sender = 1L, messageId = 1L),
    )
    GroupEchoFollow.classify(group("冲", sender = 3L), hist, "冲", cfg()) shouldBe Some(Left(()))
  }

  it should "ignore private chat and disabled config" in {
    val hist = Seq(
      record(2, "冲", sender = 2L, messageId = 2L),
      record(1, "冲", sender = 1L, messageId = 1L),
    )
    val pm = PrivateMessage(
      postType = "message",
      messageType = "private",
      messageId = 9L,
      senderId = 2L,
      selfId = 9L,
      time = 1L,
      message = "冲",
      rawMessage = "冲",
      font = 0L,
      subType = None,
      sender = SenderInfo(2L),
      outbound = noopOut,
    )
    GroupEchoFollow.classify(pm, hist, "冲", cfg()) shouldBe None
    GroupEchoFollow.classify(group("冲"), hist, "冲", cfg(enabled = false)) shouldBe None
  }

  "GroupEchoFollow.decide" should "use preferred names and expand quoted bot messages in history" in {
    val userPromptRef = new AtomicReference[String]("")
    val c = cfg()
    val stubClient = new OpenAiChatClient(() => c) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] =
        ZIO.succeed {
          userPromptRef.set(user)
          "跟"
        }
    }
    val botPrev = record(1L, "别起哄了", sender = 9L, messageId = 10L).copy(senderName = "艾尔菲斯")
    val hist = Seq(
      record(3L, "冲", sender = 22L, messageId = 12L).copy(senderName = "Sinar"),
      record(2L, "[CQ:reply,id=10]冲", sender = 11L, messageId = 11L).copy(senderName = "神父今天填坑了吗"),
    )
    val event = GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = 99L,
      senderId = 22L,
      selfId = 9L,
      time = 1L,
      message = "冲",
      rawMessage = "冲",
      font = 0L,
      subType = None,
      groupId = 88L,
      sender = SenderInfo(22L, nickname = Some("Sinar")),
      outbound = noopOut,
    )
    val verdict = TestSupport.runZio {
      GroupEchoFollow.decide(
        event = event,
        hit = GroupEchoFollow.Hit("冲", Set(11L, 22L)),
        client = stubClient,
        cfg = () => c,
        preferredNamesLookup = _ => ZIO.succeed(Map(11L -> "习子", 22L -> "喵君")),
        lookupMessageById = id => ZIO.succeed(if (id == 10L) Some(botPrev) else None),
        recentHistoryLookup = (_, _) => ZIO.succeed(hist),
        characterName = () => "艾尔菲斯",
      )
    }
    verdict shouldBe GroupEchoFollow.Verdict.Follow
    val prompt = userPromptRef.get()
    prompt should include("习子：[引用]你：别起哄了冲")
    prompt should include("喵君：冲")
    prompt should not include "神父今天填坑了吗"
    prompt should not include "Sinar"
  }
}
