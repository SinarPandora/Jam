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
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

class ChatFallbackLullSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def awaitUntil(cond: => Boolean, timeoutMs: Long = 2000L): Task[Unit] = {
    val start = System.currentTimeMillis()
    def loop: Task[Unit] =
      if (cond) ZIO.unit
      else if (System.currentTimeMillis() - start >= timeoutMs) ZIO.unit
      else ZIO.sleep(Duration.fromMillis(10)) *> loop
    loop
  }

  private def makeGroupMsg(id: Long, text: String, sender: Long, groupId: Long, out: OutboundGateway): GroupMessage =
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
    messageId: Long = 1L,
    postType: String = "message",
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      postType = postType,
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
      lullMs = 40L,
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
    )

  private def noopMemory: MemoryEngine = new MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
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

  private final class RecordingGate(
    decision: AtomicReference[GateDecision] = new AtomicReference(Engage),
  ) extends ReplyGate {
    val markCount = new AtomicInteger(0)
    private val spoken = new AtomicBoolean(false)

    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(decision.get())
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.succeed { spoken.set(false); () }
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((3, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(spoken.get())
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.succeed {
      spoken.set(true)
      markCount.incrementAndGet()
      ()
    }
    def setDecision(d: GateDecision): Unit = decision.set(d)
    def alreadySpoken: Boolean = spoken.get()
  }

  private def makeService(
    cfg: LlmChatConfig,
    gate: RecordingGate,
    history: Seq[MessageRecord],
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
    client: OpenAiChatClient,
  ): ChatFallbackService =
    new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => gate,
      replyJudge = replyJudge,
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

  "ChatFallbackService.latestIsBotSelf" should "detect bot as newest usable line and skip placeholders" in {
    ChatFallbackService.latestIsBotSelf(
      Seq(record(1, "我先说", sender = 9L), record(2, "人类", sender = 3L)),
      selfId = 9L,
    ) shouldBe true

    ChatFallbackService.latestIsBotSelf(
      Seq(record(1, "人类", sender = 3L), record(2, "更早的自己", sender = 9L)),
      selfId = 9L,
    ) shouldBe false

    ChatFallbackService.latestIsBotSelf(
      Seq(
        record(1, "占位", sender = 9L, messageId = -1L, postType = "placeholder"),
        record(2, "人类", sender = 3L),
      ),
      selfId = 9L,
    ) shouldBe false
  }

  "ChatFallbackService lull" should "void the slot without judging when the newest line is the bot" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val lullJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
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
      ): Task[String] = ZIO.succeed("不该发出去")
    }
    val history = Seq(record(1, "我刚回过了", sender = 9L), record(2, "冷场前那句", sender = 3L))
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, lull, _, _, _) =>
        if (lull) {
          lullJudgeCalls.incrementAndGet()
          ZIO.succeed(Verdict.Short)
        } else ZIO.succeed(Verdict.Skip)
      },
      client,
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(10L, "有人吗", 3L, 9301L, recordingOutbound(sent)))
        _ <- awaitUntil(gate.markCount.get() >= 1)
      } yield ()
    }

    gate.markCount.get() shouldBe 1
    gate.alreadySpoken shouldBe true
    lullJudgeCalls.get() shouldBe 0
    sent.asScala.toList shouldBe Nil
  }

  it should "mark lullSpoken when the lull judge returns Skip" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate()
    val lullJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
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
      ): Task[String] = ZIO.succeed("不该发出去")
    }
    val history = Seq(record(1, "冷场前那句", sender = 3L))
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, lull, _, _, _) =>
        if (lull) {
          lullJudgeCalls.incrementAndGet()
          ZIO.succeed(Verdict.Skip)
        } else ZIO.succeed(Verdict.Skip)
      },
      client,
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(11L, "冷场测试", 3L, 9302L, recordingOutbound(sent)))
        _ <- awaitUntil(gate.markCount.get() >= 1 && lullJudgeCalls.get() >= 1)
      } yield ()
    }

    lullJudgeCalls.get() shouldBe 1
    gate.markCount.get() shouldBe 1
    gate.alreadySpoken shouldBe true
    sent.asScala.toList shouldBe Nil
  }

  it should "mark lullSpoken when the gate skips the lull path" in {
    val sent = new CopyOnWriteArrayList[String]()
    val gate = new RecordingGate(new AtomicReference(Skip("冷却中")))
    val lullJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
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
      ): Task[String] = ZIO.succeed("不该发出去")
    }
    val history = Seq(record(1, "冷场前那句", sender = 3L))
    val service = makeService(
      cfg,
      gate,
      history,
      { (_, lull, _, _, _) =>
        if (lull) {
          lullJudgeCalls.incrementAndGet()
          ZIO.succeed(Verdict.Short)
        } else ZIO.succeed(Verdict.Skip)
      },
      client,
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(12L, "门禁跳过冷场", 3L, 9303L, recordingOutbound(sent)))
        _ <- awaitUntil(gate.markCount.get() >= 1)
      } yield ()
    }

    gate.markCount.get() shouldBe 1
    gate.alreadySpoken shouldBe true
    lullJudgeCalls.get() shouldBe 0
    sent.asScala.toList shouldBe Nil
  }
}
