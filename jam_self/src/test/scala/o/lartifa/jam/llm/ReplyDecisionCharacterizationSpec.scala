package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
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
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*

/**
 * 表征测试：钉死当前「说不说」编排顺序（迁移 ReplyDecision 模块前后必须仍绿）。
 * 只观察行为，不改生产逻辑。可观察点：是否发送、是否调 buildJudgeHint、裁判 silence、冷场占名额、跟读是否截走裁判。
 */
class ReplyDecisionCharacterizationSpec extends AnyFlatSpec with Matchers {

  private val MemoryHintMarker = "【表征·记忆软信号】"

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

  private def record(id: Long, text: String, sender: Long, messageId: Long = 1L): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      timestamp = LocalDateTime.now(),
    )

  /** 共用底配：关冷场、关跟读默认由用例再开；burst/debounce=0 以便立刻判。 */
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
      lullMs = 0L,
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
      echoFollowEnabled = false,
      interjectionBudgetEnabled = false,
    )

  private final class RecordingMemory extends MemoryEngine {
    val judgeHintCalls = new AtomicInteger(0)
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
    override def buildJudgeHint(
      chat: ChatInfo,
      event: ChatMessage,
      recentLines: Seq[String],
      currentText: String,
    ): Task[String] =
      ZIO.succeed {
        judgeHintCalls.incrementAndGet()
        MemoryHintMarker
      }
  }

  private def alwaysOpenGate: ReplyGate = new ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((2, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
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
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
    new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        2L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(
        flag: String,
        requestType: String,
        approve: Boolean,
        reason: String,
      ): Unit = ()
    }

  private def stubClient(cfg: LLMChatConfig, body: String = "表征短回"): OpenAiChatClient =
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
      ): Task[String] = ZIO.succeed(body)
    }

  private def makeService(
    cfg: LLMChatConfig,
    memory: MemoryEngine,
    gate: ReplyGate,
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
    client: OpenAiChatClient,
    history: Seq[MessageRecord] = Nil,
    echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict] =
      (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Skip),
    replyLinesJudge: (
      ChatMessage,
      List[TopicLineGrouper.CandidateLine],
      String,
      Set[Long],
      Seq[MessageRecord],
    ) => Task[Map[String, LineAction]] = ChatFallbackService.DefaultReplyLinesJudge,
  ): ChatFallbackService =
    new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => memory,
      replyGate = () => gate,
      replyJudge = replyJudge,
      echoFollowJudge = echoFollowJudge,
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(history),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = replyLinesJudge,
    )

  "表征·立刻回 Direct" should "裁判 Skip 仍发送，且不调用 buildJudgeHint" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val silenceSeen = new CopyOnWriteArrayList[String]()
    val cfg = baseConfig
    val service = makeService(
      cfg,
      memory,
      alwaysOpenGate,
      { (_, _, silence, _, _) =>
        silenceSeen.add(silence)
        ZIO.succeed(Verdict.Skip)
      },
      stubClient(cfg, "立刻应一声"),
    )

    run {
      for {
        _ <- service.maybeReply(
          makeGroupMsg(1L, "[CQ:at,qq=9] 在吗", 10L, 9501L, recordingOutbound(sent)),
        )
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("立刻应一声")
    memory.judgeHintCalls.get() shouldBe 0
    silenceSeen.asScala.exists(_.contains(MemoryHintMarker)) shouldBe false
  }

  "表征·立刻回 NameOnly" should "裁判 Skip 时不发送，且不调用 buildJudgeHint" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val service = makeService(
      cfg,
      memory,
      alwaysOpenGate,
      { (_, _, silence, _, _) =>
        judgeCalls.incrementAndGet()
        silence.contains(MemoryHintMarker) shouldBe false
        ZIO.succeed(Verdict.Skip)
      },
      stubClient(cfg, "不该发出去"),
    )

    run {
      service.maybeReply(
        makeGroupMsg(2L, "你们觉得艾尔菲斯今天怎样", 10L, 9502L, recordingOutbound(sent)),
      ) *> ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    judgeCalls.get() should be >= 1
    memory.judgeHintCalls.get() shouldBe 0
  }

  "表征·普通单线" should "裁判 silence 含记忆软信号；Skip 不发送" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val silenceSeen = new CopyOnWriteArrayList[String]()
    val cfg = baseConfig.copy(interjectionBudgetEnabled = false, echoFollowEnabled = false)
    val service = makeService(
      cfg,
      memory,
      alwaysOpenGate,
      { (_, lull, silence, _, _) =>
        lull shouldBe false
        silenceSeen.add(silence)
        ZIO.succeed(Verdict.Skip)
      },
      stubClient(cfg),
    )

    run {
      service.maybeReply(
        makeGroupMsg(3L, "今天天气不错", 10L, 9503L, recordingOutbound(sent)),
      ) *> ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    memory.judgeHintCalls.get() should be >= 1
    silenceSeen.asScala.exists(_.contains(MemoryHintMarker)) shouldBe true
  }

  "表征·门禁 Skip" should "普通路径不发送且不跑闲聊裁判" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val judgeCalls = new AtomicInteger(0)
    val gate = new RecordingGate(new AtomicReference(Skip("冷却中")))
    val cfg = baseConfig.copy(interjectionBudgetEnabled = false, echoFollowEnabled = false)
    val service = makeService(
      cfg,
      memory,
      gate,
      { (_, _, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      stubClient(cfg),
    )

    run {
      service.maybeReply(
        makeGroupMsg(4L, "路人闲聊一句", 10L, 9504L, recordingOutbound(sent)),
      ) *> ZIO.sleep(Duration.fromMillis(80))
    }

    sent.asScala.toList shouldBe Nil
    judgeCalls.get() shouldBe 0
    memory.judgeHintCalls.get() shouldBe 0
  }

  "表征·群插话多线" should "裁判前调用 buildJudgeHint（经沉默提示拼记忆）" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val linesSilence = new CopyOnWriteArrayList[String]()
    val cfg = baseConfig.copy(
      interjectionBudgetEnabled = true,
      echoFollowEnabled = false,
      interjectionDebounceMs = 0L,
      interjectionMaxWaitMs = 0L,
      maxDeepLines = 1,
      maxLightLines = 2,
    )
    val service = makeService(
      cfg,
      memory,
      alwaysOpenGate,
      (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      stubClient(cfg),
      replyLinesJudge = { (_, candidates, silence, _, _) =>
        linesSilence.add(silence)
        ZIO.succeed(candidates.map(_.id -> LineAction.Skip).toMap)
      },
    )

    run {
      for {
        _ <- service.maybeReply(
          makeGroupMsg(5L, "插话窗口这一句", 10L, 9505L, recordingOutbound(sent)),
        )
        _ <- awaitUntil(memory.judgeHintCalls.get() >= 1 || linesSilence.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe Nil
    memory.judgeHintCalls.get() should be >= 1
    linesSilence.asScala.exists(_.contains(MemoryHintMarker)) shouldBe true
  }

  "表征·跟读" should "跟读发出后不调用闲聊 replyJudge" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val replyJudgeCalls = new AtomicInteger(0)
    val text = "哈哈哈"
    val cfg = baseConfig.copy(
      echoFollowEnabled = true,
      interjectionBudgetEnabled = false,
      echoFollowMaxChars = 40,
      echoFollowMinHumans = 2,
    )
    val history = Seq(
      record(2, text, sender = 2L, messageId = 20L),
      record(1, text, sender = 1L, messageId = 10L),
    )
    val service = makeService(
      cfg,
      memory,
      alwaysOpenGate,
      { (_, _, _, _, _) =>
        replyJudgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      stubClient(cfg, "闲聊不该发出去"),
      history = history,
      echoFollowJudge = (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Follow),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(20L, text, 2L, 9506L, recordingOutbound(sent)))
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List(text)
    replyJudgeCalls.get() shouldBe 0
  }

  "表征·冷场" should "裁判 Skip 仍 markLullSpoken，且会调 buildJudgeHint" in {
    val sent = new CopyOnWriteArrayList[String]()
    val memory = new RecordingMemory
    val gate = new RecordingGate()
    val lullJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(
      lullMs = 40L,
      interjectionBudgetEnabled = false,
      echoFollowEnabled = false,
    )
    val history = Seq(record(1, "冷场前那句", sender = 3L))
    val service = makeService(
      cfg,
      memory,
      gate,
      { (_, lull, silence, _, _) =>
        if (lull) {
          lullJudgeCalls.incrementAndGet()
          silence.contains(MemoryHintMarker) shouldBe true
          ZIO.succeed(Verdict.Skip)
        } else ZIO.succeed(Verdict.Skip)
      },
      stubClient(cfg, "不该发出去"),
      history = history,
    )

    run {
      for {
        _ <- service.maybeReply(
          makeGroupMsg(11L, "冷场测试", 3L, 9507L, recordingOutbound(sent)),
        )
        _ <- awaitUntil(gate.markCount.get() >= 1 && lullJudgeCalls.get() >= 1)
      } yield ()
    }

    lullJudgeCalls.get() shouldBe 1
    gate.markCount.get() shouldBe 1
    memory.judgeHintCalls.get() should be >= 1
    sent.asScala.toList shouldBe Nil
  }
}
