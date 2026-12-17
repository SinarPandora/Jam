package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.*
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

/**
 * 群忙碌日历 + 叫醒窗 + 忙短回：ReplyDecisionModule 接线表征。
 */
class ReplyDecisionBusyHoursSpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone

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

  private def groupMsg(id: Long, text: String, groupId: Long = 8801L): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = 10L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(10L),
      outbound = noopOutbound,
    )

  private def privateMsg(id: Long, text: String): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = "private",
      messageId = id,
      senderId = 10L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      sender = SenderInfo(10L),
      outbound = noopOutbound,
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
      replyGate = GateSettings(
        cooldownMs = 0L,
        maxRepliesPerMin = 99,
        topicShiftQuietMessages = 0,
        topicShiftQuietMs = 0L,
        wakeActiveWindowMs = 60_000L,
        busyAckText = "我在忙呢",
      ),
    )

  private final class RecordingMemory extends MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
  }

  private final class OpenGate extends ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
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

  private def msAt(hour: Int, minute: Int): Long =
    LocalDateTime.of(2026, 6, 15, hour, minute).atZone(zone).toInstant.toEpochMilli

  /** mode=busy，09:00-12:00 忙碌。 */
  private def busyRuntime(): BusyHoursRuntime = {
    val cal = TestSupport.runZio(
      ActivityCalendar.make(
        loadRaw = (_, name) =>
          ZIO.succeed {
            name match {
              case ActivityCalendarLogic.ModeKey   => Some("busy")
              case ActivityCalendarLogic.RangesKey => Some("09:00-12:00")
              case _                               => None
            }
          },
        ttlMs = 0L,
      ),
    )
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    BusyHoursRuntime.make(cal, wake)
  }

  private def unsetRuntime(): BusyHoursRuntime = {
    val cal = TestSupport.runZio(ActivityCalendar.make((_, _) => ZIO.succeed(None), ttlMs = 0L))
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    BusyHoursRuntime.make(cal, wake)
  }

  private def makeModule(
    cfg: LLMChatConfig,
    busy: BusyHoursRuntime,
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict] =
      (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
    nowMs: () => Long,
  ): ReplyDecisionModule =
    new ReplyDecisionModule(
      replyGate = () => new OpenGate,
      replyJudge = replyJudge,
      echoFollowJudge = (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Skip),
      replyLinesJudge = (_, _, _, _, _) => ZIO.succeed(Map.empty[String, LineAction]),
      memoryEngine = () => new RecordingMemory,
      recentHistory = (_, _) => ZIO.succeed(Seq.empty[MessageRecord]),
      thinkEnabled = () => false,
      client = stubClient(cfg),
      cfg = () => cfg,
      buildCandidateLines = (_, _, _, _) => ZIO.succeed(Nil),
      asideHint = (_, _, _) => ZIO.succeed(""),
      usesDefaultReplyJudge = false,
      usesDefaultReplyLinesJudge = false,
      topicShiftSilence = TestSupport.runZio(TopicShiftSilence.make),
      nameShutMute = TestSupport.runZio(NameShutMute.make),
      busyHours = busy,
      effectiveFrequency = identity,
      nextPercent = () => 0,
      nowMs = nowMs,
    )

  "unset calendar" should "keep existing normal/immediate behavior" in {
    val clock = new AtomicLong(msAt(10, 0))
    val judge = new AtomicInteger(0)
    val module = makeModule(
      baseConfig,
      unsetRuntime(),
      replyJudge = { (_, _, _, _, _) =>
        judge.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      nowMs = () => clock.get(),
    )
    val event = groupMsg(1L, "今天吃啥")
    val chat = ChatInfo(event)
    TestSupport.runZio(
      module.decideNormal(event, chat, baseConfig, "今天吃啥", Set(1L), skipGate = false),
    ) shouldBe a[ReplyDecision.Single]
    judge.get() shouldBe 1
  }

  "busy calendar" should "skip normal, busy-ack without wake, Direct arm+reply, NameOnly skip" in {
    val busy = busyRuntime()
    val clock = new AtomicLong(msAt(10, 30))
    val judge = new AtomicInteger(0)
    val module = makeModule(
      baseConfig,
      busy,
      replyJudge = { (_, _, _, _, _) =>
        judge.incrementAndGet()
        ZIO.succeed(Verdict.Short)
      },
      nowMs = () => clock.get(),
    )
    val event = groupMsg(2L, "今天吃啥")
    val chat = ChatInfo(event)

    TestSupport.runZio(
      module.decideNormal(event, chat, baseConfig, "今天吃啥", Set(2L), skipGate = false),
    ) shouldBe a[ReplyDecision.Skip]
    judge.get() shouldBe 0

    val ack = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(3L, "你怎么不说话"),
        chat,
        baseConfig,
        "你怎么不说话",
        Set(3L),
        ChatFallbackService.ImmediateKind.None,
      ),
    )
    ack shouldBe ReplyDecision.BusyAck("我在忙呢")
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe false

    val nameOnly = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(4L, "艾尔菲斯怎么看"),
        chat,
        baseConfig,
        "艾尔菲斯怎么看",
        Set(4L),
        ChatFallbackService.ImmediateKind.NameOnly,
      ),
    )
    nameOnly shouldBe a[ReplyDecision.Skip]
    judge.get() shouldBe 0

    val direct = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(5L, "艾尔菲斯回来聊聊"),
        chat,
        baseConfig,
        "艾尔菲斯回来聊聊",
        Set(5L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    )
    direct shouldBe a[ReplyDecision.Single]
    judge.get() shouldBe 1
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe true

    // 窗内普通闲聊放行
    TestSupport.runZio(
      module.decideNormal(
        groupMsg(6L, "然后呢"),
        chat,
        baseConfig,
        "然后呢",
        Set(6L),
        skipGate = false,
      ),
    ) shouldBe a[ReplyDecision.Single]
    judge.get() shouldBe 2

    // 续命：再 Direct 刷 armedAt
    clock.set(msAt(10, 30) + 50_000L)
    TestSupport.runZio(
      module.decideImmediate(
        groupMsg(7L, "艾尔菲斯在吗"),
        chat,
        baseConfig,
        "艾尔菲斯在吗",
        Set(7L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    ) shouldBe a[ReplyDecision.Single]
    clock.set(msAt(10, 30) + 50_000L + 50_000L) // 距上次 arm 约 50s，仍在 60s 窗内
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe true

    // 忙短回仍不续命：清窗后再 Ack
    clock.set(msAt(10, 30) + 200_000L)
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe false
    val ack2 = TestSupport.runZio(
      module.decideImmediate(
        groupMsg(8L, "艾尔菲斯怎么不说话"),
        chat,
        baseConfig,
        "艾尔菲斯怎么不说话",
        Set(8L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    )
    ack2 shouldBe ReplyDecision.BusyAck("我在忙呢")
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe false
  }

  it should "not apply busy gate to private chat" in {
    val busy = busyRuntime()
    val clock = new AtomicLong(msAt(10, 30))
    val module = makeModule(baseConfig, busy, nowMs = () => clock.get())
    val event = privateMsg(9L, "你怎么不说话")
    val chat = ChatInfo(event)
    TestSupport.runZio(
      module.decideImmediate(
        event,
        chat,
        baseConfig,
        "你怎么不说话",
        Set(9L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    ) shouldBe a[ReplyDecision.Single]
  }
}
