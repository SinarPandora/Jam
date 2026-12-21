package o.lartifa.jam.llm

import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.*
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.testing.TestSupport
import zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** 离开后补看单测共用的配置、假历史和 ChatFallbackService。 */
trait CatchUpUnreadSpecSupport {

  protected val zone: ZoneId = ActivityCalendarLogic.DefaultZone
  protected val alwaysBusyMorning: BusyPeriodSettings = BusyPeriodSettings(
    windows = List(ActivityCalendarLogic.TimeRange(8 * 60, 11 * 60 + 30)),
    periodMinutes = 20,
    busyRatio = 1.0,
  )

  protected def toLocal(ms: Long): LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())

  protected def msAt(hour: Int, minute: Int): Long =
    LocalDateTime.of(2026, 6, 15, hour, minute).atZone(zone).toInstant.toEpochMilli

  protected def rec(
    id: Long,
    text: String,
    msgId: Long,
    senderId: Long,
    tsMs: Long,
    groupId: Long,
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = msgId,
      messageType = "group",
      postType = "message",
      senderId = senderId,
      senderName = s"用户$senderId",
      selfId = 9L,
      groupId = groupId,
      timestamp = toLocal(tsMs),
    )

  protected def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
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

  protected def baseConfig: LLMChatConfig =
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

  protected final class CountingMemory(observed: AtomicInteger) extends MemoryEngine {
    def dialogueContextSize: Int = 8
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
    override def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] =
      ZIO.succeed { observed.incrementAndGet(); () }
  }

  protected final class OpenGate extends ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  protected def stubClient(cfg: LLMChatConfig, body: String): OpenAiChatClient =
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

  protected def scheduleRuntime(settings: () => BusyPeriodSettings): BusyHoursRuntime = {
    val cal = TestSupport.runZio(ActivityCalendar.make((_, _) => ZIO.succeed(None), ttlMs = 0L))
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    BusyHoursRuntime.make(cal, wake, settings)
  }

  protected def catchUpService(
    cfg: LLMChatConfig,
    client: OpenAiChatClient,
    history: CopyOnWriteArrayList[MessageRecord],
    linesJudge: (
      ChatMessage,
      List[TopicLineGrouper.CandidateLine],
      String,
      Set[Long],
      Seq[MessageRecord],
    ) => Task[Map[String, LineAction]],
    busyHours: BusyHoursRuntime = BusyHoursTestSupport.unsetRuntime,
    tracker: CatchUpAwayTracker = new CatchUpAwayTracker,
    recentHistoryNewestFirst: Option[() => Seq[MessageRecord]] = None,
  ): ChatFallbackService =
    new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => new CountingMemory(new AtomicInteger(0)),
      replyGate = () => new OpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) =>
        ZIO.succeed(recentHistoryNewestFirst.map(_()).getOrElse(history.asScala.toList.reverse)),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(s"用户$sid")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = linesJudge,
      visionEnabled = () => false,
      busyHours = busyHours,
      effectiveFrequency = identity,
      nextPercent = () => 0,
      preferredNamesLookup = _ => ZIO.succeed(Map.empty),
      catchUpAwayTracker = tracker,
    )
}
