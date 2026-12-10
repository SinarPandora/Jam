package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{NameShutMute, ReplyGate, TopicCardReplyGate, TopicShiftSilence}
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
 * LLM 闲聊：未命中兜底 + SXDL 软命中改写（含防抖 / Focus 共规划）。
 *
 * 调度缝（本类）vs 判决（[[ReplyDecisionModule]]）：
 * - 本类：`SenderBurst` / `InterjectionWindow` / 思考后重跑 / 冷场闹钟 / 忙与占坑 / 拼 prompt 与发送
 * - 模块：到点后的「说不说」顺序（立刻回、普通、插话、冷场裁判）
 */
class ChatFallbackService(
  protected val client: OpenAiChatClient = OpenAiChatClient.shared,
  protected val embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  protected val cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  protected val debouncer: ChatDebouncer = ChatDebouncer.shared,
  protected val memoryEngine: () => MemoryEngine = () => TopicCardMemoryEngine.shared,
  protected val replyGate: () => ReplyGate = () => TopicCardReplyGate.shared,
  protected val replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict] =
    ChatFallbackService.DefaultReplyJudge,
  protected val echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict] =
    (event, hit, exclude) => GroupEchoFollow.decide(event, hit, excludeMessageIds = exclude),
  protected val sessionAllowed: ChatInfo => Boolean = chat => LLMChatSessionGate.isAllowed(chat),
  protected val thinkEnabled: () => Boolean = () => LLMThinkGate.isEnabled,
  protected val characterName: () => String = () => JamConfig.config.name,
  protected val recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]] =
    (event, limit) => JamContext.messagePool.lasts(event, limit, 1),
  protected val lookupMessageById: Long => Task[Option[MessageRecord]] =
    id => ChatFallbackService.defaultLookupMessage(id),
  protected val lookupSenderName: (ChatInfo, Long) => Task[Option[String]] =
    (chat, senderId) => ChatFallbackService.defaultLookupSenderName(chat, senderId),
  protected val recordBotReply: (ChatMessage, String) => Task[Boolean] =
    ChatFallbackService.DefaultRecordBotReply,
  protected val recordReplyPlaceholder: (ChatMessage, String) => Task[Boolean] =
    (event, placeholder) => JamContext.messagePool.recordAPlaceholder(event, placeholder),
  protected val recordBotReplyWithId: Option[(ChatMessage, String, Long) => Task[Boolean]] = None,
  protected val replyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]] = ChatFallbackService.DefaultReplyLinesJudge,
  protected val visionEnabled: () => Boolean = () => LLMVisionGate.isEnabled,
  protected val topicShiftSilence: TopicShiftSilence = TopicShiftSilence.shared,
  protected val nameShutMute: NameShutMute = NameShutMute.shared,
  protected val effectiveFrequency: Int => Int = c => LLMReplyFrequency.effective(c),
  protected val nextPercent: () => Int = () => java.util.concurrent.ThreadLocalRandom.current().nextInt(100),
) extends ChatFallbackBase
  with ChatFallbackOrchestration
  with ChatFallbackExpand
  with ChatFallbackImmediate
  with ChatFallbackInterjection
  with ChatFallbackSingleReply
  with ChatFallbackMultiReply
  with ChatFallbackDelivery {
  protected def logDebug(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).debug(msg))
    catch { case _: Throwable => () }
  protected def logInfo(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).log(msg))
    catch { case _: Throwable => () }
  protected def logWarning(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).warning(msg))
    catch { case _: Throwable => () }
  protected val bursts = new SenderBurst(debouncer)
  protected val interjectionWindow = new InterjectionWindow()
  protected val sxdlFirstAt = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  protected val coordinator: ReplyCoordinator = new ReplyCoordinator(
    debouncer,
    onAfterThink = pending => scheduleRerunAfterThink(pending),
  )
  protected lazy val decisionModule: ReplyDecisionModule = new ReplyDecisionModule(
    replyGate = replyGate,
    replyJudge = replyJudge,
    echoFollowJudge = echoFollowJudge,
    replyLinesJudge = replyLinesJudge,
    memoryEngine = memoryEngine,
    recentHistory = recentHistory,
    thinkEnabled = thinkEnabled,
    client = client,
    cfg = cfg,
    buildCandidateLines = buildCandidateLines,
    asideHint = asideHint,
    usesDefaultReplyJudge = replyJudge eq ChatFallbackService.DefaultReplyJudge,
    usesDefaultReplyLinesJudge = replyLinesJudge eq ChatFallbackService.DefaultReplyLinesJudge,
    topicShiftSilence = topicShiftSilence,
    nameShutMute = nameShutMute,
    effectiveFrequency = effectiveFrequency,
    nextPercent = nextPercent,
  )


}

object ChatFallbackService {
  private[llm] final case class OutboundBubble(
    outboundText: String,
    plainText: String,
    targetSenderId: Long,
  )

  private[llm] val DefaultReplyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict] =
    (event, lull, silence, turn, exclude) =>
      ReplyJudge.decide(
        event,
        lull,
        silenceHint = silence,
        currentText = Option(turn).filter(_.nonEmpty),
        excludeMessageIds = exclude,
      )

  private[llm] val DefaultReplyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]] =
    (event, candidates, silence, exclude, history) =>
      ReplyJudge.decideLines(
        event,
        candidates,
        silenceHint = silence,
        excludeMessageIds = exclude,
        historyOverride = Some(history),
      )

  private[llm] val DefaultRecordBotReply: (ChatMessage, String) => Task[Boolean] =
    (event, text) => JamContext.messagePool.recordBotSaid(event, text)

  def defaultLookupMessage(messageId: Long): Task[Option[MessageRecord]] =
    ChatFallbackSupport.defaultLookupMessage(messageId)

  val shared: ChatFallbackService = new ChatFallbackService()

  type ImmediateKind = ChatFallbackTriggers.ImmediateKind
  val ImmediateKind = ChatFallbackTriggers.ImmediateKind
  type VisionImageLine = ChatFallbackVision.VisionImageLine
  val VisionImageLine = ChatFallbackVision.VisionImageLine

  private[llm] def formatInlinePersonaFacts(raw: String): String =
    ChatFallbackSupport.formatInlinePersonaFacts(raw)
  val DeepThinkUserHint: String = ChatFallbackSupport.DeepThinkUserHint
  val AskPlainUserHint: String = ChatFallbackSupport.AskPlainUserHint

  def formatDeepThinkReply(
    raw: String, maxChars: Int, splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4, softJunkGuard: Boolean = true,
  ): List[String] =
    ChatFallbackSupport.formatDeepThinkReply(raw, maxChars, splitInTwo, mergeProb, nextDouble, maxLines, softJunkGuard)

  def mentionsCharacterName(message: String, characterName: String): Boolean =
    ChatFallbackTriggers.mentionsCharacterName(message, characterName)
  def startsWithCharacterName(message: String, characterName: String): Boolean =
    ChatFallbackTriggers.startsWithCharacterName(message, characterName)
  def latestIsBotSelf(history: Seq[MessageRecord], selfId: Long): Boolean =
    ChatFallbackSupport.latestIsBotSelf(history, selfId)

  def defaultLookupSenderName(
    chat: ChatInfo, senderId: Long,
    socialPool: SocialMemoryPool = SocialMemoryPool.shared,
    messagePool: MessagePool = JamContext.messagePool,
  ): Task[Option[String]] =
    ChatFallbackSupport.defaultLookupSenderName(chat, senderId, socialPool, messagePool)

  def preferredNamesByQQ(
    qqIds: Iterable[Long], socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  ): Task[Map[Long, String]] =
    ChatFallbackSupport.preferredNamesByQQ(qqIds, socialPool)

  def senderNameResolver(
    history: Seq[MessageRecord], selfId: Long, characterName: String,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
  ): Long => Option[String] =
    ChatFallbackSupport.senderNameResolver(history, selfId, characterName, preferredNamesByQQ)

  def isQuoteBotMessage(rawMessage: String, selfId: Long, quotedRecords: Seq[MessageRecord]): Boolean =
    ChatFallbackTriggers.isQuoteBotMessage(rawMessage, selfId, quotedRecords)

  def classifyImmediateTrigger(
    event: ChatMessage, c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): ImmediateKind =
    ChatFallbackTriggers.classifyImmediateTrigger(event, c, characterName)

  def classifyImmediateTrigger(
    event: ChatMessage, c: LLMChatConfig, characterName: String, quotedRecords: Seq[MessageRecord],
  ): ImmediateKind =
    ChatFallbackTriggers.classifyImmediateTrigger(event, c, characterName, quotedRecords)

  def formatPlainReply(
    raw: String, maxChars: Int, splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4, softJunkGuard: Boolean = true,
  ): List[String] =
    ChatFallbackSupport.formatPlainReply(raw, maxChars, splitInTwo, mergeProb, nextDouble, maxLines, softJunkGuard)

  def tokenBudget(c: LLMChatConfig, rich: Boolean, webSearch: Boolean): Int =
    ChatFallbackSupport.tokenBudget(c, rich, webSearch)

  def visionImageLines(
    visionOn: Boolean, replyScoped: Boolean, currentSpeaker: String, currentText: String,
    history: Seq[VisionImageLine],
  ): List[VisionImageLine] =
    ChatFallbackVision.visionImageLines(visionOn, replyScoped, currentSpeaker, currentText, history)

  def visionImageTexts(
    visionOn: Boolean, replyScoped: Boolean, currentText: String, historyMessages: Seq[String],
  ): List[String] =
    ChatFallbackVision.visionImageTexts(visionOn, replyScoped, currentText, historyMessages)

  def formatVisionAttribution(speakers: Seq[String]): String =
    ChatFallbackVision.formatVisionAttribution(speakers)
  def stripTurnSpeakerPrefix(turn: String): String =
    ChatFallbackVision.stripTurnSpeakerPrefix(turn)
  def collectApprovedPhotoIds(
    approved: Seq[ReplyBudgetEnforcer.ApprovedLine], historyNewestFirst: Seq[MessageRecord],
  ): Set[Long] =
    ChatFallbackVision.collectApprovedPhotoIds(approved, historyNewestFirst)
  def looksLikeImageFollowup(text: String): Boolean =
    ChatFallbackVision.looksLikeImageFollowup(text)

  def selectVisionSlots(
    visionOn: Boolean, replyScoped: Boolean, currentSenderId: Long, currentPlainText: String,
    slots: Seq[ChatCurrentImages.PhotoSlot], historyNewestFirst: Seq[MessageRecord],
    approvedMessageIds: Option[Set[Long]] = None,
  ): List[ChatCurrentImages.PhotoSlot] =
    ChatFallbackVision.selectVisionSlots(
      visionOn, replyScoped, currentSenderId, currentPlainText, slots, historyNewestFirst, approvedMessageIds,
    )

  def formatVisionSlotAttribution(
    allSlots: Seq[ChatCurrentImages.PhotoSlot], downloadedSlotIndices: Set[Int],
  ): String =
    ChatFallbackVision.formatVisionSlotAttribution(allSlots, downloadedSlotIndices)

  def toLabeledImages(images: List[ChatCurrentImages.VisionImage]): List[OpenAiChatClient.LabeledImage] =
    ChatFallbackVision.toLabeledImages(images)

  def visionImageLinesForTurn(
    visionOn: Boolean, replyScoped: Boolean, event: ChatMessage, currentText: String,
    history: Seq[MessageRecord], preferredNamesByQQ: Map[Long, String],
  ): List[VisionImageLine] =
    ChatFallbackVision.visionImageLinesForTurn(
      visionOn, replyScoped, event, currentText, history, preferredNamesByQQ,
    )

  def isImmediateTrigger(
    event: ChatMessage, c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): Boolean =
    ChatFallbackTriggers.isImmediateTrigger(event, c, characterName)
}
