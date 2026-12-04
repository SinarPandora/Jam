package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate, Skip}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Runtime, Task, Unsafe, ZIO}

import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*

class ChatFallbackEchoFollowSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def awaitUntil(cond: => Boolean, timeoutMs: Long = 2500L): Task[Unit] = {
    val start = System.currentTimeMillis()
    def loop: Task[Unit] =
      if (cond) ZIO.unit
      else if (System.currentTimeMillis() - start >= timeoutMs) ZIO.unit
      else ZIO.sleep(Duration.fromMillis(10)) *> loop
    loop
  }

  private def makeGroupMsg(
    id: Long,
    text: String,
    sender: Long,
    groupId: Long,
    out: OutboundGateway,
  ): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender),
      outbound = out,
    )

  private def record(
    id: Long,
    text: String,
    sender: Long,
    messageId: Long,
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      timestamp = LocalDateTime.now(),
    )

  private def baseConfig: LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "你是测试角色",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
      maxTokens = 64,
      lullMs = 0L,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = false,
      useJargon = false,
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = false,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
      personMemoryBatchMs = 180000,
      autoEventMemory = false,
      eventMemoryBatchSize = 8,
      eventMemoryBatchMs = 300000,
      eventMemoryInjectLimit = 0,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "mai_bot",
      burstMs = 0L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
      echoFollowEnabled = true,
      echoFollowMaxChars = 40,
      echoFollowMinHumans = 2,
    )

  private def noopMemory: MemoryEngine = new MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
    new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        2L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit =
        ()
    }

  private final class RecordingGate(
    decision: AtomicReference[GateDecision] = new AtomicReference(Engage),
  ) extends ReplyGate {
    val spokeCount = new AtomicInteger(0)
    val lastRepliedTo = new AtomicReference[Long](0L)

    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(decision.get())
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.succeed {
      spokeCount.incrementAndGet()
      lastRepliedTo.set(repliedTo)
      ()
    }
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((3, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
    def setDecision(d: GateDecision): Unit = decision.set(d)
  }

  private def makeService(
    cfg: LlmChatConfig,
    gate: RecordingGate,
    history: Seq[MessageRecord],
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
    echoJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict],
    client: OpenAiChatClient,
  ): ChatFallbackService =
    new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => gate,
      replyJudge = replyJudge,
      echoFollowJudge = echoJudge,
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(history),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      observePersonMemory = (_, _, _) => ZIO.unit,
    )

  private def stubClient(cfg: LlmChatConfig): OpenAiChatClient =
    new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = ZIO.succeed("闲聊不该发出去")
    }

  "ChatFallbackService echo follow" should "send the exact text and recordSpoke when judge says follow" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val replyJudgeCalls = new AtomicInteger(0)
    val echoCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val text = "哈哈哈"
    val history = Seq(
      record(2, text, sender = 2L, messageId = 20L),
      record(1, text, sender = 1L, messageId = 10L),
    )
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      { (_, hit, _) =>
        echoCalls.incrementAndGet()
        hit.text shouldBe text
        ZIO.succeed(GroupEchoFollow.Verdict.Follow)
      },
      stubClient(cfg),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(20L, text, 2L, 9401L, recordingOutbound(sent)))
        _ <- awaitUntil(sent.size() >= 1 || gate.spokeCount.get() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List(text)
    gate.spokeCount.get() shouldBe 1
    gate.lastRepliedTo.get() shouldBe 2L
    echoCalls.get() shouldBe 1
    replyJudgeCalls.get() shouldBe 0
  }

  it should "stay silent and skip ReplyJudge when echo judge says no" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val replyJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val text = "冲鸭"
    val history = Seq(
      record(2, text, sender = 2L, messageId = 22L),
      record(1, text, sender = 1L, messageId = 21L),
    )
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      { (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Skip) },
      stubClient(cfg),
    )

    run {
      service.maybeReply(makeGroupMsg(22L, text, 2L, 9402L, recordingOutbound(sent))) *>
        ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    gate.spokeCount.get() shouldBe 0
    replyJudgeCalls.get() shouldBe 0
  }

  it should "stay silent when gate skips an echo streak" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate(new AtomicReference(Skip("冷却中")))
    val replyJudgeCalls = new AtomicInteger(0)
    val echoCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val text = "好耶"
    val history = Seq(
      record(2, text, sender = 2L, messageId = 32L),
      record(1, text, sender = 1L, messageId = 31L),
    )
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      { (_, _, _) =>
        echoCalls.incrementAndGet()
        ZIO.succeed(GroupEchoFollow.Verdict.Follow)
      },
      stubClient(cfg),
    )

    run {
      service.maybeReply(makeGroupMsg(32L, text, 2L, 9403L, recordingOutbound(sent))) *>
        ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    echoCalls.get() shouldBe 0
    replyJudgeCalls.get() shouldBe 0
  }

  it should "stay silent when hard filter fails on an echo streak" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val replyJudgeCalls = new AtomicInteger(0)
    val echoCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val text = "[CQ:image,file=a.jpg]"
    val history = Seq(
      record(2, text, sender = 2L, messageId = 42L),
      record(1, text, sender = 1L, messageId = 41L),
    )
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      { (_, _, _) =>
        echoCalls.incrementAndGet()
        ZIO.succeed(GroupEchoFollow.Verdict.Follow)
      },
      stubClient(cfg),
    )

    run {
      service.maybeReply(makeGroupMsg(42L, text, 2L, 9404L, recordingOutbound(sent))) *>
        ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    echoCalls.get() shouldBe 0
    replyJudgeCalls.get() shouldBe 0
  }

  it should "fall through to ReplyJudge when there is no echo streak" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val replyJudgeCalls = new AtomicInteger(0)
    val echoCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val history = Seq(
      record(2, "今天天气不错", sender = 2L, messageId = 52L),
      record(1, "早", sender = 1L, messageId = 51L),
    )
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Skip)
      },
      { (_, _, _) =>
        echoCalls.incrementAndGet()
        ZIO.succeed(GroupEchoFollow.Verdict.Follow)
      },
      stubClient(cfg),
    )

    run {
      service.maybeReply(
        makeGroupMsg(52L, "今天天气不错", 2L, 9405L, recordingOutbound(sent)),
      ) *> ZIO.sleep(Duration.fromMillis(80))
    }

    echoCalls.get() shouldBe 0
    replyJudgeCalls.get() shouldBe 1
    sent.asScala.toList shouldBe Nil
  }
}
