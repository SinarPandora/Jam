package o.lartifa.jam.llm

import o.lartifa.jam.common.config.BusyPeriodSettings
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
 * 全局钟点段排程接到现有忙碌门禁：忙碌格挡闲聊，Direct 叫醒，私聊不挡。
 */
class ReplyDecisionBusyPeriodSpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone
  private val alwaysBusyMorning = BusyPeriodSettings(
    windows = List(ActivityCalendarLogic.TimeRange(8 * 60, 11 * 60 + 30)),
    periodMinutes = 20,
    busyRatio = 1.0,
  )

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

  private def groupMsg(id: Long, text: String): GroupMessage =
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
      groupId = 8802L,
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

  private def scheduleRuntime(settings: BusyPeriodSettings): BusyHoursRuntime = {
    val cal = TestSupport.runZio(ActivityCalendar.make((_, _) => ZIO.succeed(None), ttlMs = 0L))
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    BusyHoursRuntime.make(cal, wake, () => settings)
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

  "busy period slot" should "skip normal chat, busy-ack, Direct wake, NameOnly skip" in {
    val busy = scheduleRuntime(alwaysBusyMorning)
    val clock = new AtomicLong(msAt(9, 0))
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
    val chat = ChatInfo(groupMsg(1L, "今天吃啥"))

    TestSupport.runZio(
      module.decideNormal(groupMsg(1L, "今天吃啥"), chat, baseConfig, "今天吃啥", Set(1L), skipGate = false),
    ) shouldBe a[ReplyDecision.Skip]
    judge.get() shouldBe 0

    TestSupport.runZio(
      module.decideImmediate(
        groupMsg(2L, "你怎么不说话"),
        chat,
        baseConfig,
        "你怎么不说话",
        Set(2L),
        ChatFallbackService.ImmediateKind.None,
      ),
    ) shouldBe ReplyDecision.BusyAck("我在忙呢")

    TestSupport.runZio(
      module.decideImmediate(
        groupMsg(3L, "艾尔菲斯怎么看"),
        chat,
        baseConfig,
        "艾尔菲斯怎么看",
        Set(3L),
        ChatFallbackService.ImmediateKind.NameOnly,
      ),
    ) shouldBe a[ReplyDecision.Skip]

    TestSupport.runZio(
      module.decideImmediate(
        groupMsg(4L, "艾尔菲斯回来聊聊"),
        chat,
        baseConfig,
        "艾尔菲斯回来聊聊",
        Set(4L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    ) shouldBe a[ReplyDecision.Single]
    judge.get() shouldBe 1
    TestSupport.runZio(busy.isAwake(chat.serialize, baseConfig.replyGate, clock.get())) shouldBe true
  }

  it should "pass outside the window and in private chat" in {
    val busy = scheduleRuntime(alwaysBusyMorning)
    val clock = new AtomicLong(msAt(12, 0))
    val module = makeModule(baseConfig, busy, nowMs = () => clock.get())
    val group = groupMsg(5L, "中午好")
    TestSupport.runZio(
      module.decideNormal(group, ChatInfo(group), baseConfig, "中午好", Set(5L), skipGate = false),
    ) shouldBe a[ReplyDecision.Single]

    clock.set(msAt(9, 0))
    val priv = privateMsg(6L, "你怎么不说话")
    TestSupport.runZio(
      module.decideImmediate(
        priv,
        ChatInfo(priv),
        baseConfig,
        "你怎么不说话",
        Set(6L),
        ChatFallbackService.ImmediateKind.Direct,
      ),
    ) shouldBe a[ReplyDecision.Single]
  }

  it should "let an existing group calendar override the global schedule" in {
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
    val runtime = BusyHoursRuntime.make(cal, wake, () => alwaysBusyMorning.copy(busyRatio = 0.0))
    val mode = TestSupport.runZio(runtime.loadMode(ChatInfo(groupMsg(7L, "hi")), msAt(10, 0)))
    mode shouldBe a[ActivityCalendarLogic.CalendarMode.BusyIn]
  }
}
