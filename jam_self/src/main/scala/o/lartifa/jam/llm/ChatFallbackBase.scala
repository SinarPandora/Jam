package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{
  BusyHoursRuntime,
  NameShutMute,
  ReplyGate,
  TopicCardReplyGate,
  TopicShiftSilence,
}
import o.lartifa.jam.llm.memory.MemoryEngine
import o.lartifa.jam.llm.memory.topic_card.{NearIdleCut, TopicCardMemoryEngine}
import java.time.LocalDateTime
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.pool.{
  ExpressionJargonPool,
  JamContext,
  MessagePool,
  PersonaFactsPool,
  SemanticEmojiPool,
  SocialMemoryPool,
}
import zio.{Duration, Task, ZIO}

/**
 * ChatFallbackService 各刀共享的依赖与状态出口（纯搬家用）。
 */
private[llm] trait ChatFallbackBase {
  protected def client: OpenAiChatClient
  protected def embedder: OpenAiEmbeddingClient
  protected def cfg: () => LLMChatConfig
  protected def debouncer: ChatDebouncer
  protected def memoryEngine: () => MemoryEngine
  protected def replyGate: () => ReplyGate
  protected def replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict]
  protected def echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict]
  protected def sessionAllowed: ChatInfo => Boolean
  protected def thinkEnabled: () => Boolean
  protected def characterName: () => String
  protected def recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]]
  protected def lookupMessageById: Long => Task[Option[MessageRecord]]
  protected def lookupSenderName: (ChatInfo, Long) => Task[Option[String]]
  protected def recordBotReply: (ChatMessage, String) => Task[Boolean]
  protected def recordReplyPlaceholder: (ChatMessage, String) => Task[Boolean]
  protected def recordBotReplyWithId: Option[(ChatMessage, String, Long) => Task[Boolean]]
  protected def replyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]]
  protected def visionEnabled: () => Boolean
  protected def topicShiftSilence: TopicShiftSilence
  protected def nameShutMute: NameShutMute
  protected def busyHours: BusyHoursRuntime
  protected def effectiveFrequency: Int => Int
  protected def nextPercent: () => Int
  protected def preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]]

  protected def bursts: SenderBurst
  protected def interjectionWindow: InterjectionWindow
  protected def sxdlFirstAt: java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]
  protected def coordinator: ReplyCoordinator
  protected def decisionModule: ReplyDecisionModule
  protected def catchUpAway: CatchUpAwayTracker
  protected def catchUpContextOverride: java.util.concurrent.ConcurrentHashMap[String, Integer]

  protected def logThinkSkip(chatKey: String, detail: String): Task[Unit] =
    ZIO.logInfo(s"$detail：群=$chatKey")

  protected def logBusySkip(chatKey: String, detail: String): Task[Unit] =
    coordinator.busyElapsedMs(chatKey).flatMap { elapsed =>
      ZIO.logInfo(s"$detail：群=$chatKey，已占=${elapsed}毫秒")
    }

  protected def logSkipReason(chatKey: String, reason: String): Task[Unit] =
    if (reason == "无有效候选线，跳过裁判") ZIO.logInfo(s"$reason：群=$chatKey")
    else ZIO.logDebug(reason)
}
