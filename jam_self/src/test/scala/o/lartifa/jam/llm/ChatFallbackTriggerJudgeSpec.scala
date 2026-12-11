package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

/**
 * 立刻回触发后的发送/引用展开回归。
 * NameOnly/Direct Skip 改写等「说不说」顺序已迁到
 * [[ReplyDecisionCharacterizationSpec]] 与 [[ReplyDecisionModuleSpec]]，此处不再重复。
 */
class ChatFallbackTriggerJudgeSpec extends AnyFlatSpec with Matchers {





  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "你是测试角色",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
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
      vectorMinScore = 0.35,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = false,
      dreamContextSize = 12,
      burstMs = 0L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
    )

  private def noopMemory: MemoryEngine = new MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
  }

  private def alwaysOpenGate: ReplyGate = new ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  "ChatFallbackService" should "record outbound messageId and expand history replies without injecting hostile banter hint" in {
    val sent = new CopyOnWriteArrayList[String]()
    val recordedIds = new CopyOnWriteArrayList[(String, Long)]()
    val capturedUsers = new CopyOnWriteArrayList[String]()
    val out = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        778899L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(
        flag: String,
        requestType: String,
        approve: Boolean,
        reason: String,
      ): Unit = ()
    }
    val cfg = baseConfig
    val groupId = 9288L
    val now = java.time.LocalDateTime.now()
    val botPrev = o.lartifa.jam.database.MessageRecord(
      id = 10L,
      message = "断两个月了那还能补上吗",
      messageId = 1679429553L,
      messageType = "group",
      postType = "message",
      senderId = 9L,
      selfId = 9L,
      groupId = groupId,
      timestamp = now.minusSeconds(110),
    )
    val botMid =
      botPrev.copy(id = 11L, message = "你们俩推来推去的", messageId = 5001L, timestamp = now.minusSeconds(40))
    val humanQuote = botPrev.copy(
      id = 12L,
      message = "[CQ:reply,id=1679429553]不能补上",
      messageId = 5002L,
      senderId = 10L,
      senderName = "花匠",
      timestamp = now.minusSeconds(30),
    )
    val botRecent =
      botPrev.copy(id = 13L, message = "不亏是老局哥", messageId = 5003L, timestamp = now.minusSeconds(10))
    val client = new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = ZIO.succeed {
        capturedUsers.add(user)
        "看穿你们啦"
      }
    }
    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(botRecent, humanQuote, botMid, botPrev)),
      lookupMessageById = id => ZIO.succeed(if (id == 1679429553L) Some(botPrev) else None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      recordBotReplyWithId = Some((_, text, msgId) => ZIO.succeed { recordedIds.add((text, msgId)); true }),
    )

    TestSupport.runZio {
      for {
        _ <- service.maybeReply(TestSupport.makeGroupMsg(5004L, "[CQ:at,qq=9] 锅都给你背", 11L, groupId, out))
        _ <- TestSupport.awaitUntil(sent.size() >= 1 && recordedIds.size() >= 1, timeoutMs = 8000L)
      } yield ()
    }

    sent.asScala.toList shouldBe List("看穿你们啦")
    recordedIds.asScala.toList shouldBe List(("看穿你们啦", 778899L))
    capturedUsers.asScala.headOption.getOrElse("") should include("[引用]你：断两个月了那还能补上吗")
    capturedUsers.asScala.headOption.getOrElse("") should not include "看穿敷衍过去"
  }

  it should "label current-turn quotes of bot messages as [引用]你 while keeping @艾尔菲斯" in {
    val capturedUsers = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val out = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 2002L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2001L
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }
    val cfg = baseConfig
    val groupId = 9289L
    val now = java.time.LocalDateTime.now()
    val botPrev = o.lartifa.jam.database.MessageRecord(
      id = 20L,
      message = "喵君喵君，达芬奇亲叫我来打你啦",
      messageId = 1681396377L,
      messageType = "group",
      postType = "message",
      senderId = 9L,
      selfId = 9L,
      groupId = groupId,
      timestamp = now.minusMinutes(10),
    )
    val client = new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = ZIO.succeed {
        capturedUsers.add(user)
        "这就去揍达芬奇亲"
      }
    }
    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(botPrev)),
      lookupMessageById = id => ZIO.succeed(if (id == 1681396377L) Some(botPrev) else None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      recordBotReplyWithId = Some((_, _, _) => ZIO.succeed(true)),
    )

    TestSupport.runZio {
      service.maybeReply(
        TestSupport.makeGroupMsg(
          5010L,
          "[CQ:reply,id=1681396377][CQ:at,qq=9] 打回去",
          11L,
          groupId,
          out,
          nickname = Some("喵君"),
        ),
      ) *> TestSupport.awaitUntil(capturedUsers.size() >= 1, timeoutMs = 8000L)
    }

    val userPrompt = capturedUsers.asScala.headOption.getOrElse("")
    userPrompt should include("[引用]你：喵君喵君，达芬奇亲叫我来打你啦")
    userPrompt should include("@艾尔菲斯 打回去")
    userPrompt should not include "[引用]艾尔菲斯："
  }
}
