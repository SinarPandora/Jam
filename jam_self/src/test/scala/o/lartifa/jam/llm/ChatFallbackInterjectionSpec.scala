package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

class ChatFallbackInterjectionSpec extends AnyFlatSpec with Matchers {




  private def toLocal(ms: Long): LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())

  private def rec(
    id: Long,
    text: String,
    msgId: Long,
    senderId: Long,
    senderName: String,
    tsMs: Long,
  ): MessageRecord =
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
      debounceMs = 1500,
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
      burstMs = 1800L,
      burstContinueMs = 1800L,
      shortImmediateWaitMs = 400L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
      interjectionBudgetEnabled = true,
      interjectionDebounceMs = 80L,
      interjectionMaxWaitMs = 220L,
      interjectionMaxPendingMsgs = 4,
      judgeMaxLines = 4,
      maxDeepLines = 1,
      maxLightLines = 2,
      lightReplyMaxChars = 32,
      immediateOnQuoteBot = true,
      quoteReplyWhenInterleaved = true,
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
      ZIO.succeed { spokeCount.incrementAndGet(); () }
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
      sent.add(message)
      2L
    }
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  "ChatFallbackService interjection budget" should "keep earlier speaker topics when another user speaks in debounce window and quote-reply non-latest lines" in {
    val sent = new CopyOnWriteArrayList[String]()
    val saved = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val judgeCalls = new AtomicInteger(0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9301L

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
      ): Task[String] = ZIO.succeed(
        """[L1] 吃猪脚饭吧
          |[L2] 周末爬山我也想去""".stripMargin,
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
      thinkEnabled = () => true,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(history.asScala.toList.reverse),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(s"用户$sid")),
      recordBotReply = (_, text) => ZIO.succeed { saved.add(text); true },
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),

      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed {
          judgeCalls.incrementAndGet()
          lines.map { l =>
            l.id -> (if (l.isLatest) LineAction.Deep(think = false) else LineAction.Light)
          }.toMap
        },
    )

    val now = System.currentTimeMillis()
    val m1 = rec(1L, "中午吃什么呀", 101L, 11L, "甲", now)
    val m2 = rec(2L, "周末去爬山吗", 102L, 22L, "乙", now + 20L)

    TestSupport.runZio {
      for {
        _ <- ZIO.succeed(history.add(m1))
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(101L, "中午吃什么呀", 11L, groupId, out, timeSeconds = (now) / 1000L))
        _ <- ZIO.sleep(Duration.fromMillis(20))
        _ <- ZIO.succeed(history.add(m2))
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(102L, "周末去爬山吗", 22L, groupId, out, timeSeconds = (now + 20L) / 1000L))
        _ <- TestSupport.awaitUntil(
          sent.size() >= 2 && judgeCalls.get() >= 1 && spokeCount.get() >= 1,
          timeoutMs = 12000L,
        )
      } yield ()
    }

    judgeCalls.get() shouldBe 1
    spokeCount.get() shouldBe 1
    sent.size() shouldBe 2
    sent.get(0) shouldBe "[CQ:reply,id=101] 吃猪脚饭吧"
    sent.get(1) shouldBe "周末爬山我也想去"
    saved.asScala.toList shouldBe List("吃猪脚饭吧", "周末爬山我也想去")
  }

  it should "trigger quote-bot immediately without waiting shortImmediateWaitMs while free questions stay in interjection queue" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val cfg = baseConfig.copy(shortImmediateWaitMs = 1500L, interjectionDebounceMs = 1500L)
    val groupId = 9302L

    val botRecord = rec(1L, "昨晚打副本掉线了", 888L, 9L, "艾尔菲斯", System.currentTimeMillis() - 10_000L)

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
      ): Task[String] = ZIO.succeed("别提了气死我")
    }

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(spokeCount),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => true,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(botRecord)),
      lookupMessageById = id => ZIO.succeed(if (id == 888L) Some(botRecord) else None),
      lookupSenderName = (_, _) => ZIO.succeed(Some("甲")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),

      replyLinesJudge = (_, _, _, _, _) => ZIO.succeed(Map.empty),
    )

    val start = System.currentTimeMillis()
    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(889L, "[CQ:reply,id=888] 真掉线了吗", 11L, groupId, out, timeSeconds = System.currentTimeMillis() / 1000L))
        _ <- TestSupport.awaitUntil(sent.size() >= 1 && spokeCount.get() >= 1, timeoutMs = 1000L)
      } yield ()
    }
    val elapsed = System.currentTimeMillis() - start

    sent.asScala.toList shouldBe List("别提了气死我")
    elapsed should be < 900L
    spokeCount.get() shouldBe 1
  }

  it should "stay silent without calling generation LLM when all lines are judged Skip" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val llmCalled = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val cfg = baseConfig.copy(interjectionDebounceMs = 20L, interjectionMaxWaitMs = 50L)
    val groupId = 9303L
    val m1 = rec(1L, "为什么大家都这么困？", 301L, 11L, "甲", System.currentTimeMillis())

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
        llmCalled.incrementAndGet()
        ZIO.succeed("不应该被调用")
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
      thinkEnabled = () => true,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(m1)),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(Some("甲")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),

      replyLinesJudge = (_, lines, _, _, _) => ZIO.succeed(lines.map(_.id -> LineAction.Skip).toMap),
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(301L, "为什么大家都这么困？", 11L, groupId, out, timeSeconds = System.currentTimeMillis() / 1000L))
        _ <- ZIO.sleep(Duration.fromMillis(120))
      } yield ()
    }

    llmCalled.get() shouldBe 0
    sent.size() shouldBe 0
    spokeCount.get() shouldBe 0
  }

  it should "enforce 1 Deep + 2 Light cap even when judge over-approves and flush at maxPendingMsgs" in {
    val sent = new CopyOnWriteArrayList[String]()
    val spokeCount = new AtomicInteger(0)
    val judgeCalls = new AtomicInteger(0)
    val history = new CopyOnWriteArrayList[MessageRecord]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig.copy(interjectionDebounceMs = 5000L, interjectionMaxWaitMs = 5000L, interjectionMaxPendingMsgs = 3)
    val groupId = 9304L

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
      ): Task[String] = ZIO.succeed(
        """[L1] 线一
          |[L2] 线二
          |[L3] 线三
          |[L4] 线四""".stripMargin,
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
      thinkEnabled = () => true,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(history.asScala.toList.reverse),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(s"用户$sid")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),

      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed {
          judgeCalls.incrementAndGet()
          lines.zipWithIndex.map { case (l, idx) =>
            l.id -> (if (idx < 2) LineAction.Deep(false) else LineAction.Light)
          }.toMap
        },
    )

    val now = System.currentTimeMillis()
    val recs = List(
      rec(1L, "服务器怎么又挂了", 401L, 11L, "甲", now),
      rec(2L, "下午喝奶茶吗", 402L, 22L, "乙", now + 10L),
      rec(3L, "周末去哪里骑车", 403L, 33L, "丙", now + 20L),
    )

    val start = System.currentTimeMillis()
    TestSupport.runZio {
      for {
        _ <- ZIO.foreachDiscard(recs) { r =>
          ZIO.succeed(history.add(r)) *>
            svc.maybeReply(TestSupport.makeGroupMsg(r.messageId, r.message, r.senderId, groupId, out, timeSeconds = (now + (r.id * 10L)) / 1000L))
        }
        _ <- TestSupport.awaitUntil(sent.size() >= 3 && spokeCount.get() >= 1, timeoutMs = 1500L)
      } yield ()
    }
    val elapsed = System.currentTimeMillis() - start

    elapsed should be < 1500L
    judgeCalls.get() shouldBe 1
    sent.size() shouldBe 3
    spokeCount.get() shouldBe 1
  }

  it should "use preferred names for pending entries and expand quotes on fallback trigger line" in {
    val capturedLines = new CopyOnWriteArrayList[TopicLineGrouper.CandidateLine]()
    val out = recordingOutbound(new CopyOnWriteArrayList[String]())
    val cfg = baseConfig.copy(interjectionDebounceMs = 0L, interjectionMaxWaitMs = 0L)
    val groupId = 9305L
    val now = System.currentTimeMillis()
    val botPrev = rec(1L, "达芬奇亲叫我来打你啦", 601L, 9L, "艾尔菲斯", now - 20_000L)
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
      ): Task[String] = ZIO.succeed("")
    }
    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => countingGate(new AtomicInteger(0)),
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = id => ZIO.succeed(if (id == 601L) Some(botPrev) else None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed {
          capturedLines.addAll(lines.asJava)
          Map.empty
        },
      preferredNamesLookup = _ => ZIO.succeed(Map(11L -> "习子", 22L -> "喵君")),
    )

    val pendingMsg = TestSupport.makeGroupMsg(
      602L,
      "今天下班好晚",
      11L,
      groupId,
      out,
      nickname = Some("神父今天填坑了吗"),
    )
    val triggerMsg = TestSupport.makeGroupMsg(
      603L,
      "[CQ:reply,id=601]打回去",
      22L,
      groupId,
      out,
      nickname = Some("Sinar"),
    )

    val linesFromPending = TestSupport.runZio {
      for {
        _ <- svc.maybeReply(pendingMsg)
        _ <- TestSupport.awaitUntil(capturedLines.size() >= 1, timeoutMs = 1500L)
      } yield capturedLines.asScala.toList
    }
    linesFromPending.flatMap(_.speakers) should contain("习子")
    linesFromPending.flatMap(_.speakers) should not contain "神父今天填坑了吗"

    val fallbackLines = TestSupport.runZio {
      svc.buildCandidateLines(triggerMsg, Seq.empty, Vector.empty, cfg)
    }
    fallbackLines.flatMap(_.speakers) shouldBe List("喵君")
    fallbackLines.head.turns.head should include("[引用]你：达芬奇亲叫我来打你啦")
    fallbackLines.head.mentionsOrQuotesBot shouldBe true
  }
}
