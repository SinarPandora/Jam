package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*

class ReplySkipGuardSpec extends AnyFlatSpec with Matchers {

  "ReplySkipGuard.isSkipResponse" should "recognize standard and wrapped skip markers" in {
    ReplySkipGuard.isSkipResponse("[SKIP]") shouldBe true
    ReplySkipGuard.isSkipResponse("  [skip]  ") shouldBe true
    ReplySkipGuard.isSkipResponse("【SKIP】") shouldBe true
    ReplySkipGuard.isSkipResponse("SKIP") shouldBe true
    ReplySkipGuard.isSkipResponse("[L1] [SKIP]") shouldBe true
    ReplySkipGuard.isSkipResponse("<think>他在问杯子要群号</think>\n[SKIP]") shouldBe true
    ReplySkipGuard.isSkipResponse("[SKIP]（对方在问杯子）") shouldBe true
    ReplySkipGuard.isSkipResponse("[SKIP]: 不回") shouldBe true
  }

  it should "not swallow normal sentences that happen to contain the word skip" in {
    ReplySkipGuard.isSkipResponse("这关我直接 skip 吧") shouldBe false
    ReplySkipGuard.isSkipResponse("skip 掉这段剧情好了") shouldBe false
    ReplySkipGuard.isSkipResponse("群号问杯子呀") shouldBe false
    ReplySkipGuard.isSkipResponse("") shouldBe false
    ReplySkipGuard.isSkipResponse(null) shouldBe false
  }

  "ChatPromptBuilder.buildApprovedLinesInstruction" should "only attach skip hint to non-directed lines when enabled" in {
    val nonDirected = TopicLineGrouper.CandidateLine("L1", 10L, 1L, List("喵君"), List("喵君：群号有吗"), true, false, true, 1, 1L)
    val directed = TopicLineGrouper.CandidateLine("L2", 20L, 2L, List("杯子"), List("杯子：@艾尔菲斯 在吗"), true, true, true, 1, 2L)

    ChatPromptBuilder.buildApprovedLinesInstruction(
      List(ApprovedLine(nonDirected, LineAction.Light)),
      lightMaxChars = 32,
      deepMaxChars = 60,
      allowSkip = true,
    ) should include("[SKIP]")

    ChatPromptBuilder.buildApprovedLinesInstruction(
      List(ApprovedLine(directed, LineAction.Deep(false))),
      lightMaxChars = 32,
      deepMaxChars = 60,
      allowSkip = true,
    ) should not include "[SKIP]"

    val mixed = ChatPromptBuilder.buildApprovedLinesInstruction(
      List(ApprovedLine(nonDirected, LineAction.Light), ApprovedLine(directed, LineAction.Deep(false))),
      lightMaxChars = 32,
      deepMaxChars = 60,
      allowSkip = true,
    )
    mixed should include("[L1]")
    mixed should include("[L1] [SKIP]")
    mixed should not include "[L2] [SKIP]"
  }

  private def toLocal(ms: Long): LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())

  private def rec(id: Long, text: String, msgId: Long, senderId: Long, senderName: String, tsMs: Long): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = msgId,
      messageType = "group",
      postType = "message",
      senderId = senderId,
      senderName = senderName,
      selfId = 9L,
      timestamp = toLocal(tsMs),
    )

  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "你是测试角色",
      contextSize = 10,
      temperature = 0.5,
      timeoutMs = 5000,
      maxTokens = 64,
      debounceMs = 80,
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
      burstMs = 100L,
      burstContinueMs = 100L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
      interjectionBudgetEnabled = true,
      interjectionDebounceMs = 60L,
      interjectionMaxWaitMs = 160L,
      interjectionMaxPendingMsgs = 4,
      judgeMaxLines = 4,
      maxDeepLines = 1,
      maxLightLines = 2,
      lightReplyMaxChars = 32,
      immediateOnQuoteBot = true,
      quoteReplyWhenInterleaved = false,
    )

  private def noopMemory: MemoryEngine = new MemoryEngine {
    def dialogueContextSize: Int = 8
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
  }

  private def countingGate(spokeCount: AtomicInteger): ReplyGate = new ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] =
      ZIO.succeed(spokeCount.incrementAndGet()).unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((1, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
    new OutboundGateway {
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message); sent.size().toLong
      }
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message); sent.size().toLong
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }

  "ChatFallbackMultiReply" should "drop the reply without sending or recording spoke when model outputs [SKIP]" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val seenUser = new AtomicReference[String]("")
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val now = System.currentTimeMillis()
    val hist = Seq(
      rec(2L, "群号有吗", 502L, 12L, "喵君", now),
      rec(1L, "或者直接屏蔽那个群", 501L, 11L, "杯子", now - 2000L),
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
      ): Task[String] = {
        seenUser.set(user)
        ZIO.succeed("[SKIP]")
      }
    }

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(spokeCount),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(hist),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(if (sid == 11L) "杯子" else "喵君")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed(Map(lines.last.id -> LineAction.Light)),
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(502L, "群号有吗", 12L, 9401L, out, timeSeconds = now / 1000L))
        _ <- TestSupport.awaitUntil(seenUser.get().nonEmpty, timeoutMs = 1500L)
        _ <- ZIO.sleep(Duration.fromMillis(120))
      } yield ()
    }

    seenUser.get() should include("[SKIP]")
    sent.asScala.toList shouldBe Nil
    spokeCount.get() shouldBe 0
  }

  it should "skip only the [SKIP] line and still send the other approved line" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig.copy(interjectionDebounceMs = 5000L, interjectionMaxWaitMs = 5000L, interjectionMaxPendingMsgs = 2)
    val now = System.currentTimeMillis()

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
      ): Task[String] =
        ZIO.succeed(
          """[L1] [SKIP]
            |[L2] 18度不怕冻感冒啊""".stripMargin,
        )
    }

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(spokeCount),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(history.asScala.toList.reverse),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(s"用户$sid")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed(lines.map(_.id -> LineAction.Light).toMap),
    )

    val recs = List(
      rec(1L, "群号有吗", 601L, 12L, "喵君", now),
      rec(2L, "空调开到18度了", 602L, 13L, "路人", now + 20L),
    )

    TestSupport.runZio {
      for {
        _ <- ZIO.foreachDiscard(recs) { r =>
          ZIO.succeed(history.add(r)) *>
            svc.maybeReply(TestSupport.makeGroupMsg(r.messageId, r.message, r.senderId, 9402L, out, timeSeconds = (now + r.id * 20L) / 1000L))
        }
        _ <- TestSupport.awaitUntil(sent.size() >= 1 && spokeCount.get() >= 1, timeoutMs = 1500L)
        _ <- ZIO.sleep(Duration.fromMillis(80))
      } yield ()
    }

    sent.asScala.toList shouldBe List("18度不怕冻感冒啊")
    spokeCount.get() shouldBe 1
  }

  "ChatFallbackSingleReply" should "not attach skip hint on direct @Bot triggers" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val seenUser = new AtomicReference[String]("")
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val now = System.currentTimeMillis()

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
      ): Task[String] = {
        seenUser.set(user)
        ZIO.succeed("在的在的")
      }
    }

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(spokeCount),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(Some("喵君")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(701L, "[CQ:at,qq=9] 群号有吗", 12L, 9403L, out, timeSeconds = now / 1000L))
        _ <- TestSupport.awaitUntil(sent.size() >= 1, timeoutMs = 1500L)
      } yield ()
    }

    seenUser.get() should not include "[SKIP]"
    sent.asScala.toList shouldBe List("在的在的")
  }

  it should "drop non-directed group single reply when model outputs [SKIP]" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val seenUser = new AtomicReference[String]("")
    val out = recordingOutbound(sent)
    val cfg = baseConfig.copy(interjectionBudgetEnabled = false, debounceMs = 40)
    val now = System.currentTimeMillis()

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
      ): Task[String] = {
        seenUser.set(user)
        ZIO.succeed("[SKIP]")
      }
    }

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(spokeCount),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(Some("喵君")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(702L, "群号有吗", 12L, 9404L, out, timeSeconds = now / 1000L))
        _ <- TestSupport.awaitUntil(seenUser.get().nonEmpty, timeoutMs = 1500L)
        _ <- ZIO.sleep(Duration.fromMillis(120))
      } yield ()
    }

    seenUser.get() should include("[SKIP]")
    sent.asScala.toList shouldBe Nil
    spokeCount.get() shouldBe 0
  }
}
