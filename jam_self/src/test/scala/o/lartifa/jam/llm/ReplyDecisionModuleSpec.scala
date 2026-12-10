package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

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
import zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

/**
 * 刀 4：直接测 ReplyDecisionModule（假门禁/假裁判），不断开发送。
 * 与表征测试互补：这里钉结果类型与记忆 soft hint 是否请求。
 */
class ReplyDecisionModuleSpec extends AnyFlatSpec with Matchers {

  private val MemoryHintMarker = "【模块·记忆软信号】"



  private def noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String,
    ): Unit = ()
  }

  private def groupMsg(
    id: Long,
    text: String,
    sender: Long = 10L,
    groupId: Long = 9601L,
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
      outbound = noopOutbound,
    )

  private def record(
    id: Long,
    text: String,
    sender: Long,
    messageId: Long = 1L,
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      timestamp = LocalDateTime.now(),
    )

  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "测",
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
      interjectionBudgetEnabled = true,
      maxDeepLines = 1,
      maxLightLines = 2,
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

  private final class RecordingGate(
    decision: AtomicReference[GateDecision] = new AtomicReference(Engage),
  ) extends ReplyGate {
    private val lullSpoken = new AtomicBoolean(false)
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(decision.get())
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((2, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(lullSpoken.get())
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.succeed { lullSpoken.set(true); () }
    def setDecision(d: GateDecision): Unit = decision.set(d)
    def setLullSpoken(v: Boolean): Unit = lullSpoken.set(v)
  }

  private def stubClient(cfg: LLMChatConfig): OpenAiChatClient =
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
      ): Task[String] = ZIO.succeed("stub")
    }

  private def candidate(id: String, summary: String): TopicLineGrouper.CandidateLine =
    TopicLineGrouper.CandidateLine(
      id = id,
      lastMessageId = 1L,
      lastSenderId = 10L,
      speakers = List("甲"),
      turns = List(summary),
      isLatest = true,
      mentionsOrQuotesBot = false,
      hasQuestion = false,
      turnCount = 1,
      lastAtMs = System.currentTimeMillis(),
    )

  private def makeModule(
    cfg: LLMChatConfig,
    memory: RecordingMemory,
    gate: ReplyGate,
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
    replyLinesJudge: (
      ChatMessage,
      List[TopicLineGrouper.CandidateLine],
      String,
      Set[Long],
      Seq[MessageRecord],
    ) => Task[Map[String, LineAction]] = (_, _, _, _, _) => ZIO.succeed(Map.empty),
    echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict] =
      (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Skip),
    history: Seq[MessageRecord] = Nil,
    candidates: List[TopicLineGrouper.CandidateLine] = Nil,
    usesDefaultReplyJudge: Boolean = false,
    usesDefaultReplyLinesJudge: Boolean = false,
    topicShiftSilence: o.lartifa.jam.llm.gate.TopicShiftSilence =
      TestSupport.runZio(o.lartifa.jam.llm.gate.TopicShiftSilence.make),
    nameShutMute: o.lartifa.jam.llm.gate.NameShutMute =
      TestSupport.runZio(o.lartifa.jam.llm.gate.NameShutMute.make),
    effectiveFrequency: Int => Int = identity,
    nextPercent: () => Int = () => 0,
    nowMs: () => Long = () => System.currentTimeMillis(),
  ): ReplyDecisionModule =
    new ReplyDecisionModule(
      replyGate = () => gate,
      replyJudge = replyJudge,
      echoFollowJudge = echoFollowJudge,
      replyLinesJudge = replyLinesJudge,
      memoryEngine = () => memory,
      recentHistory = (_, _) => ZIO.succeed(history),
      thinkEnabled = () => false,
      client = stubClient(cfg),
      cfg = () => cfg,
      buildCandidateLines = (_, _, _, _) => ZIO.succeed(candidates),
      asideHint = (_, _, _) => ZIO.succeed(""),
      usesDefaultReplyJudge = usesDefaultReplyJudge,
      usesDefaultReplyLinesJudge = usesDefaultReplyLinesJudge,
      topicShiftSilence = topicShiftSilence,
      nameShutMute = nameShutMute,
      effectiveFrequency = effectiveFrequency,
      nextPercent = nextPercent,
      nowMs = nowMs,
    )

  "decideImmediate" should "not request memory hint and rewrite Direct Skip to Single Short" in {
    val memory = new RecordingMemory
    val silences = new AtomicReference(List.empty[String])
    val cfg = baseConfig
    val event = groupMsg(1L, "[CQ:at,qq=9] 在吗")
    val chat = ChatInfo(event)
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      { (_, _, silence, _, _) =>
        silences.updateAndGet(silence :: _)
        ZIO.succeed(Verdict.Skip)
      },
    )

    val decision = TestSupport.runZio(
      module.decideImmediate(
        event,
        chat,
        cfg,
        turnText = "在吗",
        excludeIds = Set(1L),
        kind = ChatFallbackService.ImmediateKind.Direct,
      ),
    )

    decision match {
      case ReplyDecision.Single(Verdict.Short, false, "在吗", true) => succeed
      case other => fail(s"unexpected $other")
    }
    memory.judgeHintCalls.get() shouldBe 0
    silences.get().exists(_.contains(MemoryHintMarker)) shouldBe false
  }

  it should "Skip on NameOnly when judge says Skip" in {
    val memory = new RecordingMemory
    val cfg = baseConfig
    val event = groupMsg(2L, "你们觉得艾尔菲斯怎样")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
    )

    val decision = TestSupport.runZio(
      module.decideImmediate(
        event,
        ChatInfo(event),
        cfg,
        "你们觉得艾尔菲斯怎样",
        Set(2L),
        ChatFallbackService.ImmediateKind.NameOnly,
      ),
    )

    decision shouldBe a[ReplyDecision.Skip]
    memory.judgeHintCalls.get() shouldBe 0
  }

  "decideNormal" should "request memory hint and Skip when judge says Skip" in {
    val memory = new RecordingMemory
    val silences = new AtomicReference(List.empty[String])
    val cfg = baseConfig.copy(echoFollowEnabled = false)
    val event = groupMsg(3L, "今天天气不错")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      { (_, lull, silence, _, _) =>
        lull shouldBe false
        silences.updateAndGet(silence :: _)
        ZIO.succeed(Verdict.Skip)
      },
    )

    val decision = TestSupport.runZio(
      module.decideNormal(event, ChatInfo(event), cfg, "今天天气不错", Set(3L), skipGate = false),
    )

    decision shouldBe a[ReplyDecision.Skip]
    memory.judgeHintCalls.get() should be >= 1
    silences.get().exists(_.contains(MemoryHintMarker)) shouldBe true
  }

  it should "Skip without judging when gate skips" in {
    val memory = new RecordingMemory
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(echoFollowEnabled = false)
    val event = groupMsg(4L, "路人一句")
    val gate = new RecordingGate(new AtomicReference(Skip("冷却中")))
    val module = makeModule(
      cfg,
      memory,
      gate,
      { (_, _, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
    )

    val decision = TestSupport.runZio(
      module.decideNormal(event, ChatInfo(event), cfg, "路人一句", Set(4L), skipGate = false),
    )

    decision shouldBe a[ReplyDecision.Skip]
    judgeCalls.get() shouldBe 0
    memory.judgeHintCalls.get() shouldBe 0
  }

  "decideInterjection" should "request memory hint before lines judge" in {
    val memory = new RecordingMemory
    val lineSilences = new AtomicReference(List.empty[String])
    val cfg = baseConfig.copy(echoFollowEnabled = false)
    val event = groupMsg(5L, "插话一句")
    val line = candidate("L1", "插话一句")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      replyLinesJudge = { (_, candidates, silence, _, _) =>
        lineSilences.updateAndGet(silence :: _)
        ZIO.succeed(candidates.map(_.id -> LineAction.Skip).toMap)
      },
      candidates = List(line),
    )

    val outcome = TestSupport.runZio(
      module.decideInterjection(event, ChatInfo(event), cfg, pending = Vector.empty, skipGate = false),
    )

    outcome.decision shouldBe a[ReplyDecision.Skip]
    outcome.markHandledUpToMsgId shouldBe Some(5L)
    memory.judgeHintCalls.get() should be >= 1
    lineSilences.get().exists(_.contains(MemoryHintMarker)) shouldBe true
  }

  it should "not mark window when gate skips" in {
    val memory = new RecordingMemory
    val cfg = baseConfig.copy(echoFollowEnabled = false)
    val event = groupMsg(6L, "被门禁拦住")
    val gate = new RecordingGate(new AtomicReference(Skip("速率上限")))
    val module = makeModule(
      cfg,
      memory,
      gate,
      (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      candidates = List(candidate("L1", "被门禁拦住")),
    )

    val outcome = TestSupport.runZio(
      module.decideInterjection(event, ChatInfo(event), cfg, Vector.empty, skipGate = false),
    )

    outcome.decision shouldBe a[ReplyDecision.Skip]
    outcome.markHandledUpToMsgId shouldBe None
    memory.judgeHintCalls.get() shouldBe 0
  }

  it should "return Multi when lines are approved" in {
    val memory = new RecordingMemory
    val cfg = baseConfig.copy(echoFollowEnabled = false)
    val event = groupMsg(7L, "深追这句")
    val line = candidate("L1", "深追这句")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      replyLinesJudge = { (_, candidates, _, _, _) =>
        ZIO.succeed(candidates.map(_.id -> LineAction.Deep(think = false)).toMap)
      },
      candidates = List(line),
    )

    val outcome = TestSupport.runZio(
      module.decideInterjection(event, ChatInfo(event), cfg, Vector.empty, skipGate = false),
    )

    outcome.decision match {
      case ReplyDecision.Multi(approved, turnText, false, anchor) =>
        approved.size shouldBe 1
        turnText shouldBe "深追这句"
        anchor.messageId shouldBe 7L
      case other => fail(s"unexpected $other")
    }
  }

  "decideLull" should "mark spoken and request memory hint when judge Skips" in {
    val memory = new RecordingMemory
    val snapCalled = new AtomicBoolean(false)
    val cfg = baseConfig
    val event = groupMsg(8L, "冷场测试")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      { (_, lull, silence, _, _) =>
        lull shouldBe true
        silence.contains(MemoryHintMarker) shouldBe true
        ZIO.succeed(Verdict.Skip)
      },
      history = Seq(record(1, "人类句", sender = 3L)),
    )

    val outcome = TestSupport.runZio(
      module.decideLull(
        event,
        ChatInfo(event),
        cfg,
        "冷场测试",
        Seq(record(1, "人类句", sender = 3L)),
        captureSnapshot = ZIO.succeed { snapCalled.set(true); (1L, 2L) },
      ),
    )

    outcome.markLullSpoken shouldBe true
    outcome.decision shouldBe a[ReplyDecision.Skip]
    outcome.lullSnapshot shouldBe None
    snapCalled.get() shouldBe true
    memory.judgeHintCalls.get() should be >= 1
  }

  it should "void with mark when newest history is bot self without judging" in {
    val memory = new RecordingMemory
    val judgeCalls = new AtomicInteger(0)
    val snapCalled = new AtomicBoolean(false)
    val cfg = baseConfig
    val event = groupMsg(9L, "有人吗")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      { (_, _, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
    )

    val outcome = TestSupport.runZio(
      module.decideLull(
        event,
        ChatInfo(event),
        cfg,
        "有人吗",
        Seq(record(1, "我刚回过了", sender = 9L), record(2, "冷场前", sender = 3L)),
        captureSnapshot = ZIO.succeed { snapCalled.set(true); (0L, 0L) },
      ),
    )

    outcome.markLullSpoken shouldBe true
    outcome.decision shouldBe a[ReplyDecision.Skip]
    judgeCalls.get() shouldBe 0
    snapCalled.get() shouldBe false
    memory.judgeHintCalls.get() shouldBe 0
  }

  it should "not mark when lull already spoken" in {
    val memory = new RecordingMemory
    val gate = new RecordingGate()
    gate.setLullSpoken(true)
    val cfg = baseConfig
    val event = groupMsg(10L, "又来")
    val module = makeModule(
      cfg,
      memory,
      gate,
      (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
    )

    val outcome = TestSupport.runZio(
      module.decideLull(
        event,
        ChatInfo(event),
        cfg,
        "又来",
        Seq(record(1, "人类", sender = 3L)),
        captureSnapshot = ZIO.succeed((0L, 0L)),
      ),
    )

    outcome.markLullSpoken shouldBe false
    outcome.decision shouldBe a[ReplyDecision.Skip]
  }

  it should "carry snapshot on Single" in {
    val memory = new RecordingMemory
    val cfg = baseConfig
    val event = groupMsg(11L, "冷场开口")
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
    )

    val outcome = TestSupport.runZio(
      module.decideLull(
        event,
        ChatInfo(event),
        cfg,
        "冷场开口",
        Seq(record(1, "人类", sender = 3L)),
        captureSnapshot = ZIO.succeed((9L, 8L)),
      ),
    )

    outcome.markLullSpoken shouldBe true
    outcome.lullSnapshot shouldBe Some((9L, 8L))
    outcome.decision match {
      case ReplyDecision.Single(Verdict.Short, false, "冷场开口", false) => succeed
      case other => fail(s"unexpected $other")
    }
  }

  "topicShiftSilence & replyFrequency" should "block normal/interjection without judging, release by time or count, and never block Direct" in {
    val memory = new RecordingMemory
    val silence = TestSupport.runZio(o.lartifa.jam.llm.gate.TopicShiftSilence.make)
    val clock = new AtomicLong(1_000L)
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(
      echoFollowEnabled = false,
      replyFrequency = 40,
      replyGate = o.lartifa.jam.llm.gate.GateSettings(
        cooldownMs = 0L,
        maxRepliesPerMin = 10,
        topicShiftQuietMessages = 3,
        topicShiftQuietMs = 30_000L,
      ),
    )
    val event = groupMsg(20L, "新话头第一句", groupId = 9699L)
    val chat = ChatInfo(event)
    val module = makeModule(
      cfg,
      memory,
      new RecordingGate(),
      { (_, _, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      replyLinesJudge = { (_, candidates, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(candidates.map(_.id -> LineAction.Light).toMap)
      },
      candidates = List(candidate("L1", "新话头第一句")),
      topicShiftSilence = silence,
      nextPercent = () => 60, // > 40 -> 频率不中
      nowMs = () => clock.get(),
    )

    TestSupport.runZio(silence.arm(chat.serialize, "刚换的新话题", 1_000L))
    TestSupport.runZio(silence.noteHumanMessage(chat.serialize))

    // 换题静默期间：decideInterjection Skip 且保留窗口（markHandledUpToMsgId = None）
    val duringSilence = TestSupport.runZio(
      module.decideInterjection(event, chat, cfg, Vector.empty, skipGate = false),
    )
    duringSilence.decision shouldBe a[ReplyDecision.Skip]
    duringSilence.markHandledUpToMsgId shouldBe None
    judgeCalls.get() shouldBe 0
    memory.judgeHintCalls.get() shouldBe 0

    // 时间先到（31s > 30s）：解除换题静默，随后命中 replyFrequency (60 >= 40) 跳过并推进水位
    clock.set(31_000L)
    val freqSkipped = TestSupport.runZio(
      module.decideInterjection(event, chat, cfg, Vector.empty, skipGate = false),
    )
    freqSkipped.decision shouldBe a[ReplyDecision.Skip]
    freqSkipped.markHandledUpToMsgId shouldBe Some(20L)
    judgeCalls.get() shouldBe 0
    TestSupport.runZio(silence.current(chat.serialize)) shouldBe None

    // Direct 立刻回：无视换题静默与 replyFrequency=0，且立刻破静默
    val zeroFreqCfg = cfg.copy(replyFrequency = 0)
    TestSupport.runZio(silence.arm(chat.serialize, "再次换题", 40_000L))
    val immediateRes = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(21L, "[CQ:at,qq=9] 看这儿", groupId = 9699L),
        chat,
        zeroFreqCfg,
        "看这儿",
        Set(21L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    )
    immediateRes shouldBe a[ReplyDecision.Single]
    TestSupport.runZio(silence.current(chat.serialize)) shouldBe None

    // NameOnly 裁判 Skip 时不破静默
    TestSupport.runZio(silence.arm(chat.serialize, "第三次换题", 50_000L))
    val nameOnlyModule = makeModule(
      zeroFreqCfg,
      memory,
      new RecordingGate(),
      (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      topicShiftSilence = silence,
    )
    val nameOnlySkip = TestSupport.runZio(
      nameOnlyModule.decideImmediate(
        groupMsg(22L, "艾尔菲斯怎么看", groupId = 9699L),
        chat,
        zeroFreqCfg,
        "艾尔菲斯怎么看",
        Set(22L),
        ChatFallbackService.ImmediateKind.NameOnly,
      ),
    )
    nameOnlySkip shouldBe a[ReplyDecision.Skip]
    TestSupport.runZio(silence.current(chat.serialize)).map(_.topicTitle) shouldBe Some("第三次换题")
  }

  it should "arm shut-mute on Direct+phrase, skip normal chat, break only on Direct, ignore NameOnly" in {
    val mute = TestSupport.runZio(o.lartifa.jam.llm.gate.NameShutMute.make)
    val clock = new AtomicLong(1_000L)
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(
      replyGate = o.lartifa.jam.llm.gate.GateSettings(
        cooldownMs = 0L,
        maxRepliesPerMin = 99,
        topicShiftQuietMessages = 0,
        topicShiftQuietMs = 0L,
        nameShutMuteMs = 60_000L,
        nameShutMutePhrases = List("闭嘴"),
        nameShutMuteAck = "好",
      ),
    )
    val event = groupMsg(30L, "艾尔菲斯闭嘴", groupId = 9702L)
    val chat = ChatInfo(event)
    val module = makeModule(
      cfg,
      new RecordingMemory,
      new RecordingGate(),
      { (_, _, _, _, _) =>
        judgeCalls.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      nameShutMute = mute,
      nowMs = () => clock.get(),
    )

    val ack = TestSupport.runZio(
      module.decideImmediate(
        event,
        chat,
        cfg,
        "艾尔菲斯闭嘴",
        Set(30L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    )
    ack shouldBe ReplyDecision.ShutMuteAck("好")
    judgeCalls.get() shouldBe 0
    TestSupport.runZio(mute.current(chat.serialize)).isDefined shouldBe true

    val normalSkip = TestSupport.runZio(
      module.decideNormal(
        groupMsg(31L, "今天吃啥", groupId = 9702L),
        chat,
        cfg,
        "今天吃啥",
        Set(31L),
        skipGate = false,
      ),
    )
    normalSkip shouldBe a[ReplyDecision.Skip]
    judgeCalls.get() shouldBe 0

    val nameOnlyStillMuted = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(32L, "你说艾尔菲斯会不会来", groupId = 9702L),
        chat,
        cfg,
        "你说艾尔菲斯会不会来",
        Set(32L),
        ChatFallbackService.ImmediateKind.NameOnly,
      ),
    )
    nameOnlyStillMuted shouldBe a[ReplyDecision.Skip]
    TestSupport.runZio(mute.current(chat.serialize)).isDefined shouldBe true
    judgeCalls.get() shouldBe 0

    val breakDirect = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(33L, "艾尔菲斯回来聊聊", groupId = 9702L),
        chat,
        cfg,
        "艾尔菲斯回来聊聊",
        Set(33L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    )
    breakDirect shouldBe a[ReplyDecision.Single]
    judgeCalls.get() shouldBe 1
    TestSupport.runZio(mute.current(chat.serialize)) shouldBe None
  }
}
