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
  client: OpenAiChatClient = OpenAiChatClient.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  debouncer: ChatDebouncer = ChatDebouncer.shared,
  memoryEngine: () => MemoryEngine = () => TopicCardMemoryEngine.shared,
  replyGate: () => ReplyGate = () => TopicCardReplyGate.shared,
  replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict] =
    ChatFallbackService.DefaultReplyJudge,
  echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict] =
    (event, hit, exclude) => GroupEchoFollow.decide(event, hit, excludeMessageIds = exclude),
  sessionAllowed: ChatInfo => Boolean = chat => LLMChatSessionGate.isAllowed(chat),
  thinkEnabled: () => Boolean = () => LLMThinkGate.isEnabled,
  characterName: () => String = () => JamConfig.config.name,
  recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]] =
    (event, limit) => JamContext.messagePool.lasts(event, limit, 1),
  lookupMessageById: Long => Task[Option[MessageRecord]] =
    id => ChatFallbackService.defaultLookupMessage(id),
  lookupSenderName: (ChatInfo, Long) => Task[Option[String]] =
    (chat, senderId) => ChatFallbackService.defaultLookupSenderName(chat, senderId),
  recordBotReply: (ChatMessage, String) => Task[Boolean] =
    ChatFallbackService.DefaultRecordBotReply,
  recordReplyPlaceholder: (ChatMessage, String) => Task[Boolean] =
    (event, placeholder) => JamContext.messagePool.recordAPlaceholder(event, placeholder),
  recordBotReplyWithId: Option[(ChatMessage, String, Long) => Task[Boolean]] = None,
  replyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]] = ChatFallbackService.DefaultReplyLinesJudge,
  visionEnabled: () => Boolean = () => LLMVisionGate.isEnabled,
  topicShiftSilence: TopicShiftSilence = TopicShiftSilence.shared,
  nameShutMute: NameShutMute = NameShutMute.shared,
  effectiveFrequency: Int => Int = c => LLMReplyFrequency.effective(c),
  nextPercent: () => Int = () => java.util.concurrent.ThreadLocalRandom.current().nextInt(100),
) {
  private def logDebug(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).debug(msg))
    catch { case _: Throwable => () }
  private def logInfo(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).log(msg))
    catch { case _: Throwable => () }
  private def logWarning(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).warning(msg))
    catch { case _: Throwable => () }
  private val bursts = new SenderBurst(debouncer)
  private val interjectionWindow = new InterjectionWindow()
  private val sxdlFirstAt = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val coordinator: ReplyCoordinator = new ReplyCoordinator(
    debouncer,
    onAfterThink = pending => scheduleRerunAfterThink(pending),
  )
  private lazy val decisionModule: ReplyDecisionModule = new ReplyDecisionModule(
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

  /**
   * `！ask`：走与普通闲聊同一套上下文装配与发送管线，但不带人设与回复风格。
   * 不改插话预算；命中公开指令时消息管线已被吞掉，不会再进 maybeReply。
   */
  def replyAsk(event: ChatMessage, question: String): Task[Unit] = {
    val c = cfg()
    val q = Option(question).map(_.trim).getOrElse("")
    if (!c.enabled || c.apiKey.isBlank || q.isEmpty) ZIO.unit
    else {
      val chat = ChatInfo(event)
      if (!sessionAllowed(chat)) ZIO.unit
      else {
        val chatKey = chat.serialize
        coordinator.beginImmediate(chatKey).flatMap { token =>
          coordinator
            .runWithRelease(chatKey, Some(token)) { handoff =>
              runReply(
                event,
                c,
                sxdlReference = "",
                turnText = Some(q),
                pace = false,
                replyToken = Some(token),
                handoff = Some(handoff),
                deepThink = false,
                immediateTrigger = true,
                omitPersonaAndStyle = true,
              )
            }
            .catchAllCause { cause =>
              ZIO.succeed(logWarning(s"！ask 回复失败：${cause.prettyPrint.take(800)}"))
            }
        }
      }
    }
  }

  /**
   * 入站调度：Burst / 插话窗口 / 思考暂缓只决定「何时」调用判决；到点后进 decide*。
   * 冷场闹钟在末尾 arm，与主路径防抖键分离。
   */
  def maybeReply(event: ChatMessage): Task[Unit] = {
    val c = cfg()
    if (!c.enabled) ZIO.unit
    else if (c.apiKey.isBlank) {
      ZIO.succeed(logDebug("LLM 闲聊已启用但未配置 api_key，跳过"))
    } else {
      val chat = ChatInfo(event)
      if (!sessionAllowed(chat)) {
        ZIO.succeed(logDebug(s"会话 ${chat.serialize} 未开闲聊，跳过"))
      } else {
        val raw = Option(event.message).getOrElse("")
        // 旁听先展开一次并复用；即使后续关看图跳过回复 / 门禁静默，有文字也进记忆
        val handled = expandRepliesWithQuotes(event, raw).flatMap { case (expanded, quotedRecords) =>
          val observe =
            memoryEngine()
              .observeIncoming(event, expanded)
              .catchAll { err =>
                ZIO.succeed(logDebug(s"记忆旁听失败：${err.getMessage}"))
              }
              .forkDaemon
              .unit
          if (!visionEnabled() && ChatCurrentImages.containsCqImage(event.message)) {
            // 关看图时不接带图消息，避免模型对着 CQ 瞎猜；旁听仍记下文字
            observe *> ZIO.succeed(logDebug("看图已关，跳过带图消息"))
          } else {
            val quotesBot =
              c.immediateOnQuoteBot &&
                ChatFallbackService.isQuoteBotMessage(raw, event.selfId, quotedRecords)
            val triggerKind = classifyTrigger(event, c, quotedRecords)
            val immediate = triggerKind != ChatFallbackService.ImmediateKind.None
            val burstKey = SenderBurst.key(chat.serialize, event.senderId)
            val shortHail =
              event.isInstanceOf[GroupMessage] &&
                immediate &&
                !quotesBot &&
                c.shortImmediateWaitMs > 0 &&
                SenderBurst.isShortImmediateHail(raw, event.selfId, characterName())
            TopicStallTracker.shared.noteHuman(chat.serialize, expanded)
            val decided =
              observe *>
                coordinator.noteHuman(chat.serialize) *>
                replyGate().noteHumanMessage(chat) *>
                topicShiftSilence.noteHumanMessage(chat.serialize) *>
                bursts.cancelOthersInChat(chat.serialize, event.senderId) *>
                (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
                 else ZIO.succeed(false)).flatMap {
                  case true =>
                    (if (immediate && !shortHail) bursts.cancel(burstKey) else ZIO.unit) *>
                      ZIO.succeed(logDebug("思考进行中，暂缓后续回复，待思考结束后重跑何时回复"))
                  case false =>
                    if (immediate && !shortHail)
                      bursts.cancel(burstKey) *>
                        debouncer.cancel(s"interject:${chat.serialize}") *>
                        runImmediatePath(
                          event,
                          chat,
                          c,
                          expanded,
                          Set(event.messageId),
                          kind = triggerKind,
                        )
                    else if (!shortHail && c.interjectionBudgetEnabled && event.isInstanceOf[GroupMessage]) {
                      val now = System.currentTimeMillis()
                      val speaker = ChatPromptBuilder.speakerOf(event)
                      val (wasSameSender, snap) = interjectionWindow.recordPending(
                        chat.serialize,
                        InterjectionWindow.PendingEntry(
                          messageId = event.messageId,
                          senderId = event.senderId,
                          senderName = speaker,
                          rawText = raw,
                          expandedText = expanded,
                          timestampMs = now,
                          event = event,
                        ),
                      )
                      val effectiveDebounce =
                        if (c.burstMs <= 0L && c.debounceMs <= 0) 0L
                        else c.interjectionDebounceMs
                      val delay = InterjectionWindow.computeDelayMs(
                        snap = snap,
                        isContinuingSameSender = wasSameSender,
                        burstMs = c.burstMs,
                        burstContinueMs = c.burstContinueMs,
                        debounceMs = effectiveDebounce,
                        maxWaitMs = c.interjectionMaxWaitMs,
                        maxPendingMsgs = c.interjectionMaxPendingMsgs,
                        nowMs = now,
                      )
                      val runCycle =
                        runInterjectionCycle(event, chat, c)
                      if (delay <= 0L)
                        debouncer.cancel(s"interject:${chat.serialize}") *> runCycle
                      else
                        debouncer.schedule(s"interject:${chat.serialize}", delay)(
                          runCycle.catchAllCause { cause =>
                            ZIO.succeed(logWarning(s"群级插空裁判失败：${cause.prettyPrint.take(800)}"))
                          },
                        )
                    } else if (c.burstMs <= 0 && !shortHail && !bursts.hasPending(burstKey))
                      judgeThenReply(event, chat, c, expanded, Set(event.messageId))
                    else {
                      val firstMs = if (shortHail) c.shortImmediateWaitMs else c.burstMs
                      val continueMs =
                        if (shortHail) c.shortImmediateWaitMs else c.burstContinueMs
                      val maxMs =
                        if (shortHail) c.shortImmediateWaitMs * 2
                        else c.burstMaxWaitMs
                      bursts.offer(
                        burstKey,
                        firstMs,
                        continueMs,
                        maxMs,
                        SenderBurst.Piece(raw, event.messageId),
                        event,
                        isImmediate = shortHail,
                      ) { (pieces, last, wasImmediate) =>
                        val joined = SenderBurst.join(pieces)
                        val ids = pieces.iterator.map(_.messageId).toSet
                        expandRepliesWithQuotes(last, joined).flatMap { case (joinedExpanded, lastQuotes) =>
                          val lastKind = classifyTrigger(last, c, lastQuotes)
                          if (wasImmediate || lastKind != ChatFallbackService.ImmediateKind.None)
                            runImmediatePath(
                              last,
                              chat,
                              c,
                              joinedExpanded,
                              ids,
                              kind = lastKind,
                            )
                          else judgeThenReply(last, chat, c, joinedExpanded, ids)
                        }
                      }
                    }
                }
            decided *> armLull(event, chat, c)
          }
        }
        // Die / NoClassDefFoundError 等不会进 catchAll；缺类时旧逻辑会整段静默
        handled.catchAllCause { cause =>
          ZIO.succeed(logWarning(s"LLM 闲聊受理失败：${cause.prettyPrint.take(800)}"))
        }
      }
    }
  }

  /**
   * SXDL 软命中改写：不过 ReplyGate，仍防抖；参考为空时由调用方静默。
   */
  def maybeRewriteFromSxdl(event: ChatMessage, references: List[String]): Task[Unit] = {
    val ref = references.map(_.trim).filter(_.nonEmpty).mkString("\n")
    if (ref.isEmpty) ZIO.unit
    else {
      val c = cfg()
      if (!c.enabled || c.apiKey.isBlank) ZIO.unit
      else {
        val chat = ChatInfo(event)
        if (!sessionAllowed(chat)) ZIO.unit
        else if (!visionEnabled() && ChatCurrentImages.containsCqImage(event.message)) {
          ZIO.succeed(logDebug("看图已关，跳过带图消息的 SXDL 改写"))
        } else {
          val immediate = shouldReplyImmediately(event, c)
          (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
           else ZIO.succeed(false)).flatMap {
            case true =>
              ZIO.succeed(logDebug("思考进行中，暂缓 SXDL 软命中改写，待思考结束后重跑何时回复"))
            case false =>
              val now = System.currentTimeMillis()
              val delay =
                if (immediate || c.debounceMs <= 0) {
                  sxdlFirstAt.remove(chat.serialize)
                  0L
                } else {
                  val firstAt = sxdlFirstAt.computeIfAbsent(chat.serialize, _ => java.lang.Long.valueOf(now))
                  val elapsed = math.max(0L, now - firstAt.longValue())
                  val cap = c.debounceMs.toLong * 2L
                  math.max(0L, math.min(c.debounceMs.toLong, cap - elapsed))
                }
              val work =
                ZIO.succeed(sxdlFirstAt.remove(chat.serialize)) *>
                  (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
                   else ZIO.succeed(false))
                    .flatMap {
                      case true =>
                        ZIO.succeed(logDebug("思考进行中，暂缓 SXDL 软命中改写，待思考结束后重跑何时回复"))
                      case false =>
                        runReply(event, c, sxdlReference = ref, immediateTrigger = immediate)
                    }
                    .catchAll { err =>
                      ZIO.succeed(logWarning(s"SXDL→LLM 改写失败：${err.getMessage}"))
                    }
              debouncer.schedule(chat.serialize, delay)(work)
          }
        }
      }
    }
  }

  private def shouldReplyImmediately(
    event: ChatMessage,
    c: LLMChatConfig,
    quotedRecords: Seq[MessageRecord] = Nil,
  ): Boolean =
    ChatFallbackService.classifyImmediateTrigger(event, c, characterName(), quotedRecords) !=
      ChatFallbackService.ImmediateKind.None

  private def classifyTrigger(
    event: ChatMessage,
    c: LLMChatConfig,
    quotedRecords: Seq[MessageRecord] = Nil,
  ): ChatFallbackService.ImmediateKind =
    ChatFallbackService.classifyImmediateTrigger(event, c, characterName(), quotedRecords)

  /**
   * 把 [CQ:reply] 换成被引用正文、[CQ:at] 换成 @人名；引用与正文换行隔开。
   * 查不到引用就原样留下；查不到人名则用 @QQ号。
   */
  private def expandReplies(event: ChatMessage, text: String): Task[String] =
    expandRepliesWithQuotes(event, text).map(_._1)

  private def expandRepliesWithQuotes(
    event: ChatMessage,
    text: String,
  ): Task[(String, List[MessageRecord])] = {
    val chat = ChatInfo(event)
    val src = Option(text).getOrElse("")
    if (src.isEmpty) ZIO.succeed((src, Nil))
    else {
      val replyIds = ReplyExpand.extractIds(src)
      val atIds = ReplyExpand.extractAtQQIds(src)
      if (replyIds.isEmpty && atIds.isEmpty) ZIO.succeed((src, Nil))
      else {
        val charName = characterName()
        for {
          replyPairs <- ZIO.foreach(replyIds)(id => lookupMessageById(id).map(id -> _))
          foundById = replyPairs.toMap
          quotedRecords = replyPairs.iterator.flatMap(_._2).toList
          fromReplies =
            replyPairs.iterator.collect {
              case (_, Some(record)) =>
                val who = Option(record.senderName).map(_.trim).filter(_.nonEmpty).getOrElse("")
                if (who.nonEmpty) Some(record.senderId -> who) else None
            }.flatten.toMap
          // 引用发言人 + @ 目标都查一遍：有首选称呼时盖过群名片
          nameIds =
            (atIds ++ fromReplies.keysIterator.toList).filter(id => id > 0 && id != event.selfId).distinct
          lookedUp <- ZIO.foreach(nameIds)(id => lookupSenderName(chat, id).map(id -> _))
        } yield {
          val fromLookup = lookedUp.iterator.collect { case (id, Some(name)) => id -> name }.toMap
          val nameOf: Long => Option[String] = { id =>
            if (id == event.selfId && charName.nonEmpty) Some(charName)
            else fromLookup.get(id).orElse(fromReplies.get(id))
          }
          val expanded = ReplyExpand.expandForChat(
            src,
            id =>
              foundById.get(id).flatten.map { record =>
                val who =
                  nameOf(record.senderId)
                    .orElse(Option(record.senderName).map(_.trim).filter(_.nonEmpty))
                    .getOrElse(s"用户${record.senderId}")
                ReplyExpand.formatQuote(who, Option(record.message).getOrElse(""))
              },
            nameOf,
          )
          (expanded, quotedRecords)
        }
      }
    }
  }

  /** 近窗闲置硬切：过期原文不进 prompt（本轮除外，本轮不在 history 里）。 */
  private def nearIdleDialogueWindow(
    collapsedNewestFirst: Seq[MessageRecord],
    selfId: Long,
    c: LLMChatConfig,
  ): Seq[MessageRecord] = {
    val hours = c.topicCard.nearIdleHours
    val kept = NearIdleCut.keepMessages(collapsedNewestFirst, selfId, LocalDateTime.now(), hours)
    if (hours > 0 && kept.size < collapsedNewestFirst.size)
      logDebug(
        s"对话近窗闲置硬切：${collapsedNewestFirst.size}→${kept.size}（near_idle_hours=$hours）",
      )
    kept
  }

  private def expandHistoryRecords(
    histRaw: Seq[MessageRecord],
    fullPool: Seq[MessageRecord],
    nameOf: Long => Option[String],
    selfId: Long,
  ): Task[Seq[MessageRecord]] = {
    val inMem = fullPool.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
    val missingIds =
      histRaw.iterator
        .flatMap(r => ReplyExpand.extractIds(Option(r.message).getOrElse("")))
        .filterNot(inMem.contains)
        .distinct
        .take(10)
        .toList
    ZIO
      .foreach(missingIds)(id => lookupMessageById(id).orLogDefault("引用消息补全失败", None).map(id -> _))
      .map { fetched =>
        val lookup = inMem ++ fetched.iterator.collect { case (id, Some(rec)) => id -> rec }.toMap
        histRaw.map { r =>
          val msg = Option(r.message).getOrElse("")
          val withQuotes =
            if (!ReplyExpand.containsReply(msg)) msg
            else
              ReplyExpand.expand(
                msg,
                id =>
                  lookup.get(id).map { q =>
                    val who =
                      if (selfId > 0L && q.senderId == selfId)
                        nameOf(selfId).getOrElse("你")
                      else
                        nameOf(q.senderId)
                          .orElse(Option(q.senderName).map(_.trim).filter(_.nonEmpty))
                          .getOrElse(s"用户${q.senderId}")
                    ReplyExpand.formatQuote(who, ReplyExpand.expandMentions(Option(q.message).getOrElse(""), nameOf))
                  },
              )
          r.copy(message = ReplyExpand.expandMentions(withQuotes, nameOf))
        }
      }
  }

  private def saveBotReply(event: ChatMessage, text: String, messageId: Long): Task[Boolean] =
    recordBotReplyWithId match {
      case Some(fn) => fn(event, text, messageId)
      case None =>
        if ((recordBotReply eq ChatFallbackService.DefaultRecordBotReply) && messageId > 0L)
          JamContext.messagePool.recordBotSaid(event, text, messageId)
        else
          recordBotReply(event, text)
    }

  private def runImmediatePath(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    kind: ChatFallbackService.ImmediateKind,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    decisionModule.decideImmediate(event, chat, c, turnText, excludeIds, kind).flatMap {
      case ReplyDecision.Skip(reason) =>
        ZIO.succeed(logDebug(reason))
      case ReplyDecision.ShutMuteAck(text) =>
        sendShutMuteAck(event, chat, c, text)
      case ReplyDecision.Single(_, deep, text, _) =>
        coordinator.tryBeginImmediate(chatKey, isDeep = deep, waitForThink = c.waitForThink).flatMap {
          case Some(token) =>
            ZIO.succeed(
              interjectionWindow.markHandledUpTo(chatKey, event.messageId, System.currentTimeMillis()),
            ) *>
              forkReply(
                event,
                chat,
                c,
                text,
                excludeIds,
                pace = false,
                token = token,
                deepThink = deep,
                immediateTrigger = true,
              )
          case None =>
            coordinator.deferDuringThink(chatKey, event, immediate = true).unit
        }
      case other =>
        ZIO.succeed(logDebug(s"立刻回路径未预期判决：$other"))
    }
  }

  /** 叫名闭嘴：发固定短回应；静音窗已在判决里 arm。 */
  private def sendShutMuteAck(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    text: String,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    coordinator.tryBeginImmediate(chatKey, isDeep = false, waitForThink = c.waitForThink).flatMap {
      case None =>
        coordinator.deferDuringThink(chatKey, event, immediate = true).unit
      case Some(token) =>
        ZIO.succeed(
          interjectionWindow.markHandledUpTo(chatKey, event.messageId, System.currentTimeMillis()),
        ) *>
          coordinator
            .runWithRelease(chatKey, Some(token)) { handoff =>
              scheduleSend(chat, 0L, Some(handoff)) {
                if (!coordinator.stillCurrent(chatKey, Some(token)))
                  ZIO.succeed(logDebug("已有更新的回复，丢掉闭嘴短回应"))
                else
                  ZIO
                    .attempt(event.respond(text))
                    .flatMap { sentId =>
                      saveBotReply(event, text, sentId)
                        .catchAll { err =>
                          ZIO.succeed(logDebug(s"记下闭嘴短回应失败：${err.getMessage}")).as(false)
                        }
                        .unit
                    } *>
                    recordReplyPlaceholder(event, "叫名闭嘴短回应")
                      .catchAll { err =>
                        ZIO.succeed(logDebug(s"写入闭嘴短回应占位失败：${err.getMessage}")).as(false)
                      }
                      .unit *>
                    replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                    topicShiftSilence.breakSilence(chatKey) *>
                    ZIO.succeed(TopicStallTracker.shared.noteBotReply(chatKey, text)) *>
                    ZIO.succeed(logDebug(s"叫名闭嘴已短回应并静音：${text.take(20)}"))
              }
            }
            .catchAllCause { cause =>
              ZIO.succeed(logWarning(s"叫名闭嘴短回应失败：${cause.prettyPrint.take(800)}"))
            }
    }
  }

  /** 调度：思考结束后再跑一遍「何时回复」（仍走 decide*，插话/普通可 skipGate）。 */
  private def scheduleRerunAfterThink(pending: PendingAfterThink): Task[Unit] =
    debouncer.schedule(s"rerun:${pending.chatKey}", 0L) {
      rerunAfterThink(pending).catchAllCause { cause =>
        ZIO.succeed(logWarning(s"思考后重跑何时回复失败：${cause.prettyPrint.take(800)}"))
      }
    }

  private def rerunAfterThink(pending: PendingAfterThink): Task[Unit] = {
    val c = cfg()
    val event = pending.event
    val chat = ChatInfo(event)
    if (!c.enabled || c.apiKey.isBlank || !sessionAllowed(chat)) ZIO.unit
    else if (!visionEnabled() && ChatCurrentImages.containsCqImage(event.message)) ZIO.unit
    else {
      val raw = Option(event.message).getOrElse("")
      expandRepliesWithQuotes(event, raw).flatMap { case (text, quotedRecords) =>
        val kind = classifyTrigger(event, c, quotedRecords)
        if (pending.hasImmediate || kind != ChatFallbackService.ImmediateKind.None)
          runImmediatePath(
            event,
            chat,
            c,
            text,
            Set(event.messageId),
            kind =
              if (kind == ChatFallbackService.ImmediateKind.None)
                ChatFallbackService.ImmediateKind.Direct
              else kind,
          )
        else if (c.interjectionBudgetEnabled && event.isInstanceOf[GroupMessage])
          runInterjectionCycle(event, chat, c, skipGate = true)
        else
          judgeThenReply(event, chat, c, text, Set(event.messageId), skipGate = true)
      }
    }
  }

  /** 群级多线插空周期：调度/忙检查在外；判决进 ReplyDecisionModule，再占坑发送。 */
  private def runInterjectionCycle(
    triggerEvent: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    skipGate: Boolean = false,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    val excludeIds = Set(triggerEvent.messageId)
    (if (c.waitForThink) coordinator.deferDuringThink(chatKey, triggerEvent, immediate = false)
     else ZIO.succeed(false)).flatMap {
      case true =>
        ZIO.succeed(logDebug("思考进行中，暂缓后续群级插空，待思考结束后重跑"))
      case false =>
        val skipIfBusy =
          if (c.replyInterruptMode == LLMChatConfig.ReplyInterruptImmediateOnly) coordinator.isBusy(chatKey)
          else ZIO.succeed(false)
        skipIfBusy.flatMap {
          case true =>
            ZIO.succeed(logDebug("当前已有回复在生成或待发，保留窗口等待下轮"))
          case false =>
            val windowSnap = interjectionWindow.snapshot(chatKey)
            decisionModule
              .decideInterjection(triggerEvent, chat, c, windowSnap.pending, skipGate)
              .flatMap { outcome =>
                val mark =
                  outcome.markHandledUpToMsgId match {
                    case Some(id) =>
                      ZIO.succeed(
                        interjectionWindow.markHandledUpTo(chatKey, id, System.currentTimeMillis()),
                      )
                    case None => ZIO.unit
                  }
                mark *> (outcome.decision match {
                  case ReplyDecision.Skip(reason) =>
                    ZIO.succeed(logDebug(reason))
                  case ReplyDecision.EchoFollow(text) =>
                    sendEchoFollow(triggerEvent, chat, c, text)
                  case ReplyDecision.Multi(approved, turnText, deep, anchorEvent) =>
                    coordinator
                      .tryBeginNormal(
                        chatKey,
                        c.replyInterruptMode,
                        isDeep = deep,
                        waitForThink = c.waitForThink,
                      )
                      .flatMap {
                        case None =>
                          (if (c.waitForThink)
                             coordinator.deferDuringThink(chatKey, anchorEvent, immediate = false)
                           else ZIO.succeed(false)).flatMap {
                            case true =>
                              ZIO.succeed(logDebug("思考刚刚启动，暂缓后续回复，待结束后重跑"))
                            case false =>
                              ZIO.succeed(logDebug("已有回复在生成或待发，跳过本轮多线开口"))
                          }
                        case Some(token) =>
                          forkMultiLineReply(
                            anchorEvent,
                            chat,
                            c,
                            approved,
                            turnText,
                            excludeIds,
                            pace = true,
                            token = token,
                            deepThink = deep,
                          )
                      }
                  case other =>
                    ZIO.succeed(logDebug(s"插话路径未预期判决：$other"))
                })
              }
        }
    }
  }

  private def buildCandidateLines(
    triggerEvent: ChatMessage,
    history: Seq[MessageRecord],
    pending: Vector[InterjectionWindow.PendingEntry],
    c: LLMChatConfig,
  ): Task[List[TopicLineGrouper.CandidateLine]] = {
    val cleanHist = ChatPromptBuilder.forPrompt(history)
    val chronologicalHist = cleanHist.reverse
    val nameIds =
      triggerEvent.senderId ::
        cleanHist.iterator
          .flatMap { r =>
            r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse(""))
          }
          .toList
    ChatFallbackService.preferredNamesByQQ(nameIds).flatMap { preferred =>
      val nameOf =
        ChatFallbackService.senderNameResolver(cleanHist, triggerEvent.selfId, characterName(), preferred)
      expandHistoryRecords(chronologicalHist, history, nameOf, triggerEvent.selfId).map { expandedHist =>
      val histById = cleanHist.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
      val fromHist = expandedHist.map { r =>
        val raw = Option(r.rawMessage).filter(_.nonEmpty).getOrElse(Option(r.message).getOrElse(""))
        val tsMs =
          Option(r.timestamp)
            .map(_.atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli)
            .getOrElse(0L)
        val quotesBot =
          triggerEvent.selfId > 0L &&
            ReplyExpand.extractIds(raw).exists(id => histById.get(id).exists(_.senderId == triggerEvent.selfId))
        TopicLineGrouper.LineMessage(
          messageId = r.messageId,
          senderId = r.senderId,
          senderName = ChatPromptBuilder.speakerLabel(
            r.senderId,
            triggerEvent.selfId,
            Option(r.senderName).getOrElse(""),
            preferred.getOrElse(r.senderId, ""),
          ),
          rawText = raw,
          expandedText = Option(r.message).getOrElse(""),
          timestampMs = tsMs,
          isBot = triggerEvent.selfId > 0L && r.senderId == triggerEvent.selfId,
          quotedBot = quotesBot,
        )
      }
      val histIds = fromHist.iterator.map(_.messageId).filter(_ > 0L).toSet
      val extraPending = pending.filterNot(p => p.messageId > 0L && histIds.contains(p.messageId)).map { p =>
        val quotesBot =
          triggerEvent.selfId > 0L &&
            ReplyExpand.extractIds(p.rawText).exists(id => histById.get(id).exists(_.senderId == triggerEvent.selfId))
        TopicLineGrouper.LineMessage(
          messageId = p.messageId,
          senderId = p.senderId,
          senderName = p.senderName,
          rawText = p.rawText,
          expandedText = p.expandedText,
          timestampMs = p.timestampMs,
          isBot = false,
          quotedBot = quotesBot,
        )
      }
      val allMsgs =
        if (extraPending.nonEmpty || (triggerEvent.messageId > 0L && histIds.contains(triggerEvent.messageId)))
          fromHist ++ extraPending
        else {
          val raw = Option(triggerEvent.message).getOrElse("")
          fromHist :+ TopicLineGrouper.LineMessage(
            messageId = triggerEvent.messageId,
            senderId = triggerEvent.senderId,
            senderName = ChatPromptBuilder.speakerOf(
              triggerEvent,
              triggerEvent.selfId,
              preferred.getOrElse(triggerEvent.senderId, ""),
            ),
            rawText = raw,
            expandedText = ReplyExpand.expandMentions(raw, nameOf),
            timestampMs = System.currentTimeMillis(),
            isBot = false,
          )
        }
      TopicLineGrouper.group(
        historyChronological = allMsgs,
        botSelfId = triggerEvent.selfId,
        characterName = characterName(),
        maxLines = c.judgeMaxLines,
      )
      }
    }
  }

  private def forkMultiLineReply(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    approved: List[ApprovedLine],
    turnText: String,
    excludeIds: Set[Long],
    pace: Boolean,
    token: ReplyToken,
    deepThink: Boolean,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    val members = if (c.focusCoplan) FocusGroups.membersOf(chat, c.focusGroups) else Nil
    val workKey =
      if (members.sizeIs >= 2) s"work:${FocusGroups.scopeKey(members)}" else s"work:$chatKey"
    val work =
      coordinator
        .runWithRelease(chatKey, Some(token)) { handoff =>
          if (members.sizeIs >= 2)
            runFocusCoplan(
              event,
              chat,
              members,
              c,
              Some(turnText),
              pace,
              Some(token),
              Some(handoff),
              deepThink = deepThink,
            )
          else
            runMultiLineReply(
              event = event,
              c = c,
              approved = approved,
              turnText = turnText,
              excludeIds = excludeIds,
              pace = pace,
              replyToken = Some(token),
              handoff = Some(handoff),
              deepThink = deepThink,
            )
        }
        .catchAllCause { cause =>
          ZIO.succeed(logWarning(s"LLM 多线闲聊失败：${cause.prettyPrint.take(800)}"))
        }
    debouncer.schedule(workKey, 0L)(work)
  }

  /** 非立即消息：忙/思考检查在外；判决进 ReplyDecisionModule，再占坑发送。 */
  private def judgeThenReply(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    skipGate: Boolean = false,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    (if (c.waitForThink) coordinator.deferDuringThink(chatKey, event, immediate = false)
     else ZIO.succeed(false)).flatMap {
      case true =>
        ZIO.succeed(logDebug("思考进行中，暂缓后续回复，待思考结束后重跑何时回复"))
      case false =>
        val skipIfBusy =
          if (c.replyInterruptMode == LLMChatConfig.ReplyInterruptImmediateOnly) coordinator.isBusy(chatKey)
          else ZIO.succeed(false)
        skipIfBusy.flatMap {
          case true =>
            ZIO.succeed(logDebug("当前已有回复在生成或待发，跳过这句"))
          case false =>
            decisionModule.decideNormal(event, chat, c, turnText, excludeIds, skipGate).flatMap {
              case ReplyDecision.Skip(reason) =>
                ZIO.succeed(logDebug(reason))
              case ReplyDecision.EchoFollow(text) =>
                sendEchoFollow(event, chat, c, text)
              case ReplyDecision.Single(_, deep, text, _) =>
                coordinator
                  .tryBeginNormal(
                    chatKey,
                    c.replyInterruptMode,
                    isDeep = deep,
                    waitForThink = c.waitForThink,
                  )
                  .flatMap {
                    case None =>
                      (if (c.waitForThink)
                         coordinator.deferDuringThink(chatKey, event, immediate = false)
                       else ZIO.succeed(false)).flatMap {
                        case true =>
                          ZIO.succeed(logDebug("思考刚刚启动，暂缓后续回复，待结束后重跑何时回复"))
                        case false =>
                          ZIO.succeed(logDebug("已有回复在生成或待发，跳过这句"))
                      }
                    case Some(token) =>
                      forkReply(
                        event,
                        chat,
                        c,
                        text,
                        excludeIds,
                        pace = true,
                        token = token,
                        deepThink = deep,
                      )
                  }
              case other =>
                ZIO.succeed(logDebug(s"普通路径未预期判决：$other"))
            }
        }
    }
  }

  /** 原样旁路发出跟读文案：不过 ReplyEcho、不经闲聊生成；成功记开口。 */
  private def sendEchoFollow(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    text: String,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    coordinator
      .tryBeginNormal(chatKey, c.replyInterruptMode, isDeep = false, waitForThink = c.waitForThink)
      .flatMap {
        case None =>
          ZIO.succeed(logDebug("已有回复在生成或待发，跳过跟读"))
        case Some(token) =>
          val delay = TypingDelay.millis(text, c.typingCharsPerSec, c.typingMaxMs)
          coordinator
            .runWithRelease(chatKey, Some(token)) { handoff =>
              scheduleSend(chat, delay, Some(handoff)) {
                if (!coordinator.stillCurrent(chatKey, Some(token)))
                  ZIO.succeed(logDebug("已有更新的回复，丢掉这次跟读"))
                else
                  ZIO
                    .attempt(event.respond(text))
                    .flatMap { sentId =>
                      saveBotReply(event, text, sentId)
                        .catchAll { err =>
                          ZIO.succeed(logDebug(s"记下跟读失败：${err.getMessage}")).as(false)
                        }
                        .unit
                    } *>
                    recordReplyPlaceholder(event, "群复读跟一句")
                      .catchAll { err =>
                        ZIO.succeed(logDebug(s"写入跟读占位失败：${err.getMessage}")).as(false)
                      }
                      .unit *>
                    replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                    topicShiftSilence.breakSilence(chatKey) *>
                    ZIO.succeed(TopicStallTracker.shared.noteBotReply(chatKey, text)) *>
                    ZIO.succeed(logDebug(s"群复读已跟：${text.take(40)}"))
              }
            }
            .catchAllCause { cause =>
              ZIO.succeed(logWarning(s"群复读跟发失败：${cause.prettyPrint.take(800)}"))
            }
      }
  }

  private def asideHint(event: ChatMessage, chat: ChatInfo, c: LLMChatConfig): Task[String] =
    if (c.attentionMs <= 0) ZIO.succeed("")
    else
      replyGate().lastReplied(chat).map { case (sender, at) =>
        ReplyJudge.asideLine(sender, event.senderId, at, System.currentTimeMillis(), c.attentionMs)
      }

  private def forkReply(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    pace: Boolean,
    token: ReplyToken,
    deepThink: Boolean,
    immediateTrigger: Boolean = false,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    val members = if (c.focusCoplan) FocusGroups.membersOf(chat, c.focusGroups) else Nil
    val workKey =
      if (members.sizeIs >= 2) s"work:${FocusGroups.scopeKey(members)}" else s"work:$chatKey"
    val work =
      coordinator
        .runWithRelease(chatKey, Some(token)) { handoff =>
          if (members.sizeIs >= 2)
            runFocusCoplan(
              event,
              chat,
              members,
              c,
              Some(turnText),
              pace,
              Some(token),
              Some(handoff),
              deepThink = deepThink,
            )
          else
            runReply(
              event,
              c,
              sxdlReference = "",
              turnText = Some(turnText),
              excludeIds = excludeIds,
              pace = pace,
              replyToken = Some(token),
              handoff = Some(handoff),
              deepThink = deepThink,
              immediateTrigger = immediateTrigger,
            )
        }
        .catchAllCause { cause =>
          ZIO.succeed(logWarning(s"LLM 闲聊兜底失败：${cause.prettyPrint.take(800)}"))
        }
    debouncer.schedule(workKey, 0L)(work)
  }

  private def scheduleSend(
    chat: ChatInfo,
    delayMs: Long,
    handoff: Option[ReplySendHandoff],
  )(effect: Task[Unit]): Task[Unit] =
    handoff match {
      case Some(h) => h.scheduleSend(debouncer, delayMs)(effect)
      case None    => debouncer.schedule(coordinator.sendKey(chat.serialize), delayMs)(effect)
    }

  /** 调度：冷场闹钟（与主路径防抖不同键）。到点后 runLull → decideLull。 */
  private def armLull(event: ChatMessage, chat: ChatInfo, c: LLMChatConfig): Task[Unit] =
    if (c.lullMs <= 0) ZIO.unit
    else
      debouncer.schedule(s"lull:${chat.serialize}", c.lullMs) {
        runLull(event).catchAll { err =>
          ZIO.succeed(logDebug(s"静音补话失败：${err.getMessage}"))
        }
      }

  /** 忙检查在外；判决进模块；开口则用裁判前快照 tryBeginLull。 */
  private def runLull(event: ChatMessage): Task[Unit] = {
    val c = cfg()
    val chat = ChatInfo(event)
    val chatKey = chat.serialize
    if (!c.enabled || c.apiKey.isBlank || !sessionAllowed(chat)) ZIO.unit
    else
      coordinator.isBusy(chatKey).flatMap {
        case true =>
          ZIO.succeed(logDebug("当前已有回复处理中，跳过静音补话"))
        case false =>
          recentHistory(event, math.max(1, c.contextSize)).flatMap { hist =>
            expandReplies(event, Option(event.message).getOrElse("")).flatMap { text =>
              decisionModule
                .decideLull(
                  event,
                  chat,
                  c,
                  text,
                  hist,
                  captureSnapshot = coordinator.snapshotForLull(chatKey),
                )
                .flatMap { outcome =>
                  val mark =
                    if (outcome.markLullSpoken) replyGate().markLullSpoken(chat)
                    else ZIO.unit
                  mark *> (outcome.decision match {
                    case ReplyDecision.Skip(reason) =>
                      ZIO.succeed(logDebug(reason))
                    case ReplyDecision.Single(_, deep, turnText, _) =>
                      outcome.lullSnapshot match {
                        case None =>
                          ZIO.succeed(logDebug("静音补话缺少裁判前快照，跳过"))
                        case Some((seenGen, seenHuman)) =>
                          coordinator.tryBeginLull(chatKey, seenGen, seenHuman, isDeep = deep).flatMap {
                            case None =>
                              ZIO.succeed(logDebug("静音补话期间已有新动静，跳过"))
                            case Some(token) =>
                              coordinator.runWithRelease(chatKey, Some(token)) { handoff =>
                                runReply(
                                  event,
                                  c,
                                  sxdlReference = "",
                                  turnText = Some(turnText),
                                  pace = true,
                                  replyToken = Some(token),
                                  handoff = Some(handoff),
                                  markLull = true,
                                  deepThink = deep,
                                )
                              }
                          }
                      }
                    case other =>
                      ZIO.succeed(logDebug(s"冷场路径未预期判决：$other"))
                  })
                }
            }
          }
      }
  }

  private def runFocusCoplan(
    event: ChatMessage,
    chat: ChatInfo,
    members: List[ChatInfo],
    c: LLMChatConfig,
    turnText: Option[String] = None,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    deepThink: Boolean = false,
  ): Task[Unit] = {
    val rawTrigger = turnText.getOrElse(Option(event.message).getOrElse(""))
    for {
      triggerText <- expandReplies(event, rawTrigger)
      ctx <- FocusCoplan.gatherMemberContext(members, math.max(c.focusContextSize, 1))
      shownTrigger =
        if (visionEnabled()) ChatCurrentImages.redactCqImages(triggerText)
        else triggerText
      prompt = FocusCoplan.buildPrompt(
        persona = c.persona,
        members = members,
        memberContext = ctx,
        trigger = chat,
        triggerText = shownTrigger,
        triggerSpeaker = ChatPromptBuilder.speakerOf(event),
      )
      images =
        if (visionEnabled())
          ChatCurrentImages.extractAll(
            List(triggerText),
            c.visionMaxBytes,
            c.visionMaxSide,
            c.visionMaxCount,
            c.visionDownloadMaxBytes,
            c.visionMozJpegPath,
          )
        else Nil
      tokens =
        if (deepThink)
          math.max(c.reflectMaxTokens, 80 * members.size)
        else
          math.max(
            ChatFallbackService.tokenBudget(
              c,
              rich = shouldReplyImmediately(event, c) || images.nonEmpty,
              webSearch = LLMWebSearchGate.isEnabled,
            ),
            80 * members.size,
          )
      user =
        if (deepThink) prompt.user + ChatFallbackService.DeepThinkUserHint
        else prompt.user
      raw <- client.complete(
        prompt.system,
        user,
        maxTokensOverride = Some(tokens),
        webSearch = LLMWebSearchGate.isEnabled,
        images = images.map(_.dataUrl),
        imageDetail = c.visionDetail,
        deepThink = deepThink,
      )
      cleanedRaw = if (deepThink) ReplyBubbles.stripThinking(raw) else raw
      actions = FocusCoplan.parsePlan(cleanedRaw, members, chat)
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          ZIO.succeed(logDebug("已有更新的回复，丢掉这次共规划"))
        else if (actions.isEmpty)
          ZIO.succeed(logDebug("Focus 共规划无动作，跳过发送"))
        else {
          val sample = actions.iterator.map(_.say).mkString
          val delay =
            if (pace) TypingDelay.millis(sample, c.typingCharsPerSec, c.typingMaxMs) else 0L
          scheduleSend(chat, delay, handoff) {
            if (!coordinator.stillCurrent(chat.serialize, replyToken))
              ZIO.succeed(logDebug("已有更新的回复，丢掉这次共规划"))
            else
              FocusCoplan.deliver(actions, event) *>
                replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                topicShiftSilence.breakSilence(chat.serialize) *>
                (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize))
                 else ZIO.unit)
          }
        }
    } yield ()
  }

  private def runReply(
    event: ChatMessage,
    c: LLMChatConfig,
    sxdlReference: String,
    turnText: Option[String] = None,
    excludeIds: Set[Long] = Set.empty,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    markLull: Boolean = false,
    deepThink: Boolean = false,
    immediateTrigger: Boolean = false,
    omitPersonaAndStyle: Boolean = false,
  ): Task[Unit] = {
    val chat = ChatInfo(event)
    val rawCurrent = turnText.getOrElse(Option(event.message).getOrElse(""))
    val placeholder =
      if (omitPersonaAndStyle) "！ask提问"
      else if (sxdlReference.nonEmpty) "SXDL改写"
      else "LLM闲聊兜底"
    // 有明确引用时，看图只带本轮（展开后已含引用里的图），不把旁边无关历史图塞进去
    val replyScopedVision =
      ReplyExpand.containsReply(Option(event.message).getOrElse("")) ||
        ReplyExpand.containsReply(rawCurrent)
    for {
      currentText <- expandReplies(event, rawCurrent)
      engine = memoryEngine()
      ctxSize = engine.dialogueContextSize
      // 多取一些，滤掉占位脏行与合并连发气泡后仍尽量凑满引擎窗长
      history <- recentHistory(event, math.min(200, ctxSize * 3 + 8)).orLogDefault("单线回复读取近期消息失败", Seq.empty)
      dropIds = excludeIds + event.messageId
      cleanHistory = ChatPromptBuilder.forPrompt(history.filterNot(record => dropIds.contains(record.messageId)))
      collapsedHistory = ChatPromptBuilder.collapseConsecutiveBotTurns(cleanHistory, event.selfId)
      histRaw = nearIdleDialogueWindow(collapsedHistory, event.selfId, c).take(ctxSize)
      preferredNames <- ChatFallbackService.preferredNamesByQQ(
        event.senderId :: histRaw.iterator.flatMap { r =>
          r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse(""))
        }.toList,
      )
      nameOf = ChatFallbackService.senderNameResolver(
        cleanHistory,
        event.selfId,
        characterName(),
        preferredNames,
      )
      hist <- expandHistoryRecords(histRaw, history, nameOf, event.selfId)
      visionOn = visionEnabled()
      justSaid =
        if (visionOn) ChatCurrentImages.redactCqImages(currentText)
        else currentText
      // hist 是最新在前的倒序，取最近 3 条反转为时间正序且始终去掉图片 CQ 码供向量检索
      recentLines = hist
        .take(3)
        .reverse
        .map(r => ChatPromptBuilder.formatRecord(r, event.selfId, redactImages = true))
      bits <- engine.loadForPrompt(
        chat,
        event,
        recentLines = recentLines,
        currentText = justSaid,
        history = hist,
      )
      noteRaw = bits.socialMemory
      note =
        if (!omitPersonaAndStyle) noteRaw
        else
          noteRaw
            .map(ChatPromptBuilder.stripAskSelfPersona)
            .map(_.trim)
            .filter(_.nonEmpty)
      eventMem = bits.eventMemory
      expr <-
        if (omitPersonaAndStyle) ZIO.succeed("")
        else loadExpressionHabits(chat, currentText, c)
      facts <-
        if (omitPersonaAndStyle) ZIO.succeed("")
        else
          loadPersonaFacts(
            currentText,
            c,
            recentPlain = hist.take(2).reverse.map(r => Option(r.message).getOrElse("")),
          )
      // 黑话只走网感注入；旧 jargon_terms 通道已退役
      jargon = ""
      focus <- FocusGroups.siblingContextBlock(chat, c.focusGroups, c.focusContextSize)
      searchOn = LLMWebSearchGate.isEnabled
      visionPreferred = preferredNames ++ bits.preferredNamesByQQ
      dialoguePrep = ChatPromptBuilder.prepareDialogueWithPhotos(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        redactHistoryImages = visionOn,
        annotatePhotoSpeakers = visionOn,
        currentTextOverride = Some(currentText),
        preferredNamesByQQ = visionPreferred,
      )
      selectedSlots = ChatFallbackService.selectVisionSlots(
        visionOn = visionOn,
        replyScoped = replyScopedVision,
        currentSenderId = event.senderId,
        currentPlainText = justSaid,
        slots = dialoguePrep.photoSlots,
        historyNewestFirst = hist,
      )
      images = ChatCurrentImages.extractSlots(
        selectedSlots,
        c.visionMaxBytes,
        c.visionMaxSide,
        c.visionMaxCount,
        c.visionDownloadMaxBytes,
        c.visionMozJpegPath,
      )
      _ = if (dialoguePrep.photoSlots.nonEmpty) {
        val allDesc = dialoguePrep.photoSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
        val pickedDesc =
          if (selectedSlots.isEmpty) "无"
          else selectedSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
        val sentDesc =
          if (images.isEmpty) "无"
          else images.map(i => s"${i.speaker}#${i.slotIndex}").mkString("、")
        logInfo(
          s"看图归属：触发人=${dialoguePrep.currentSpeaker}，对话图=[$allDesc]，选中=[$pickedDesc]，实际送视觉=[$sentDesc]",
        )
      }
      visionAttribution = ChatFallbackService.formatVisionSlotAttribution(
        dialoguePrep.photoSlots,
        images.iterator.map(_.slotIndex).filter(_ > 0).toSet,
      )
      hasVision = images.nonEmpty
      prompt = ChatPromptBuilder.build(
        persona =
          if (omitPersonaAndStyle) ChatPromptBuilder.AskPersona
          else c.persona,
        history = hist,
        current = event,
        botSelfId = event.selfId,
        personNote = note,
        personHeaderOverride = bits.socialHeaderOverride,
        expressionHabits = expr,
        jargonHints = jargon,
        focusContext = focus,
        eventMemory = eventMem,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap && !omitPersonaAndStyle,
        personaFacts = facts,
        preferenceMemory = if (omitPersonaAndStyle) None else bits.preferenceMemory,
        preferenceHeaderOverride =
          if (omitPersonaAndStyle) None else bits.preferenceHeaderOverride,
        netSenseMemory = bits.netSenseMemory,
        netSenseHeaderOverride = bits.netSenseHeaderOverride,
        webSearch = searchOn,
        vision = hasVision,
        currentTextOverride = Some(dialoguePrep.currentText),
        sxdlReference = if (omitPersonaAndStyle) "" else sxdlReference,
        redactHistoryImages = visionOn,
        replyRules =
          if (omitPersonaAndStyle) ChatPromptBuilder.AskRules
          else c.replyRulesPrompt,
        preferredNamesByQQ = bits.preferredNamesByQQ,
        preparedDialogue = Some(dialoguePrep),
      )
      stallHard =
        if (omitPersonaAndStyle) ""
        else TopicStallTracker.shared.replyHardHint(chat.serialize)
      user = {
        val base =
          if (deepThink && !omitPersonaAndStyle) prompt.user + ChatFallbackService.DeepThinkUserHint
          else prompt.user
        val withAttr =
          if (visionAttribution.isEmpty) base
          else s"$base\n\n$visionAttribution"
        val withStall = if (stallHard.isEmpty) withAttr else s"$withAttr\n\n$stallHard"
        if (omitPersonaAndStyle)
          withStall + ChatFallbackService.AskPlainUserHint
        else withStall
      }
      richReply = immediateTrigger || shouldReplyImmediately(event, c) || hasVision
      baseTokenBudget =
        if (deepThink && !omitPersonaAndStyle) c.reflectMaxTokens
        else
          ChatFallbackService.tokenBudget(
            c,
            rich = richReply,
            webSearch = searchOn,
          )
      tokenBudget =
        bits.recapMaxTokens.map(n => math.max(baseTokenBudget, n)).getOrElse(baseTokenBudget)
      // 思考档生成可以长，说出来仍按富文本字数上限收，避免说明文刷屏（大白饭问题）
      baseCharBudget =
        if (deepThink || richReply || searchOn || omitPersonaAndStyle) c.maxCharsRich
        else c.maxChars
      charBudget =
        bits.recapMaxChars.map(n => math.max(baseCharBudget, n)).getOrElse(baseCharBudget)
      (photoSenders, nonPhotoSpeakers) = ImageAttributionGuard.collectSpeakerSets(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        preferredNamesByQQ = visionPreferred,
        photoSlots = dialoguePrep.photoSlots,
      )
      reply <- completeWithAttributionGuard(
        system = prompt.system,
        user = user,
        tokenBudget = tokenBudget,
        webSearch = searchOn,
        images = ChatFallbackService.toLabeledImages(images),
        imageDetail = c.visionDetail,
        deepThink = deepThink && !omitPersonaAndStyle,
        photoSenders = photoSenders,
        nonPhotoSpeakers = nonPhotoSpeakers,
      )
      maxLines = if (bits.isRecap && !omitPersonaAndStyle) 12 else if (omitPersonaAndStyle) 8 else 4
      rawParts =
        if (deepThink && !omitPersonaAndStyle)
          ChatFallbackService.formatDeepThinkReply(
            reply,
            charBudget,
            c.splitReplyInTwo,
            maxLines = maxLines,
            softJunkGuard = c.softJunkGuard,
          )
        else
          ChatFallbackService.formatPlainReply(
            reply,
            charBudget,
            c.splitReplyInTwo,
            maxLines = maxLines,
            softJunkGuard = if (omitPersonaAndStyle) false else c.softJunkGuard,
          )
      parts = rawParts.filterNot(p =>
        ImageAttributionGuard.findMisattributedSpeaker(p, photoSenders, nonPhotoSpeakers).isDefined,
      )
      cleaned = parts.mkString("\n")
      ownLines = ReplyEcho.recentOwn(history, event.selfId)
      emoji <- if (omitPersonaAndStyle) ZIO.succeed(None) else pickEmoji(cleaned, c)
      firstDelay =
        if (parts.isEmpty) 0L
        else if (pace && !immediateTrigger && !shouldReplyImmediately(event, c))
          TypingDelay.millis(parts.head, c.typingCharsPerSec, c.typingMaxMs)
        else 0L
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          ZIO.succeed(logDebug("已有更新的回复，丢掉这句"))
        else if (parts.isEmpty)
          ZIO.succeed(logDebug("LLM 返回空内容，跳过发送"))
        else if (ReplyEcho.tooClose(cleaned, ownLines))
          ZIO.succeed(logDebug("和刚说过的太像，丢掉"))
        else
          scheduleSend(chat, firstDelay, handoff) {
            deliverBubbles(
              event = event,
              chat = chat,
              parts = parts,
              emoji = emoji,
              placeholder = placeholder,
              justSaid = justSaid,
              engine = engine,
              c = c,
              replyToken = replyToken,
              markLull = markLull,
              deepThink = deepThink && !omitPersonaAndStyle,
            )
          }
    } yield ()
  }

  private def runMultiLineReply(
    event: ChatMessage,
    c: LLMChatConfig,
    approved: List[ApprovedLine],
    turnText: String,
    excludeIds: Set[Long],
    pace: Boolean,
    replyToken: Option[ReplyToken],
    handoff: Option[ReplySendHandoff],
    deepThink: Boolean,
  ): Task[Unit] = {
    val chat = ChatInfo(event)
    val placeholder = "LLM闲聊兜底"
    val replyScopedVision = ReplyExpand.containsReply(Option(event.message).getOrElse(""))
    for {
      currentText <- expandReplies(event, turnText)
      engine = memoryEngine()
      ctxSize = engine.dialogueContextSize
      history <- recentHistory(event, math.min(200, ctxSize * 3 + 8)).orLogDefault("多线回复读取近期消息失败", Seq.empty)
      dropIds = excludeIds + event.messageId
      cleanHistory = ChatPromptBuilder.forPrompt(history.filterNot(record => dropIds.contains(record.messageId)))
      collapsedHistory = ChatPromptBuilder.collapseConsecutiveBotTurns(cleanHistory, event.selfId)
      histRaw = nearIdleDialogueWindow(collapsedHistory, event.selfId, c).take(ctxSize)
      preferredNames <- ChatFallbackService.preferredNamesByQQ(
        event.senderId :: histRaw.iterator.flatMap { r =>
          r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse(""))
        }.toList,
      )
      nameOf = ChatFallbackService.senderNameResolver(
        cleanHistory,
        event.selfId,
        characterName(),
        preferredNames,
      )
      hist <- expandHistoryRecords(histRaw, history, nameOf, event.selfId)
      visionOn = visionEnabled()
      justSaid =
        if (visionOn) ChatCurrentImages.redactCqImages(currentText)
        else currentText
      recentLines = hist
        .take(3)
        .reverse
        .map(r => ChatPromptBuilder.formatRecord(r, event.selfId, redactImages = true))
      bits <- engine.loadForPrompt(
        chat,
        event,
        recentLines = recentLines,
        currentText = justSaid,
        history = hist,
      )
      note = bits.socialMemory
      expr <- loadExpressionHabits(chat, currentText, c)
      facts <- loadPersonaFacts(
        currentText,
        c,
        recentPlain = hist.take(2).reverse.map(r => Option(r.message).getOrElse("")),
      )
      jargon = ""
      focus <- FocusGroups.siblingContextBlock(chat, c.focusGroups, c.focusContextSize)
      searchOn = LLMWebSearchGate.isEnabled
      visionPreferred = preferredNames ++ bits.preferredNamesByQQ
      dialoguePrep = ChatPromptBuilder.prepareDialogueWithPhotos(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        redactHistoryImages = visionOn,
        annotatePhotoSpeakers = visionOn,
        currentTextOverride = Some(currentText),
        preferredNamesByQQ = visionPreferred,
      )
      approvedPhotoEligibleIds = ChatFallbackService.collectApprovedPhotoIds(approved, hist)
      selectedSlots = ChatFallbackService.selectVisionSlots(
        visionOn = visionOn,
        replyScoped = replyScopedVision,
        currentSenderId = event.senderId,
        currentPlainText = justSaid,
        slots = dialoguePrep.photoSlots,
        historyNewestFirst = hist,
        approvedMessageIds = Some(approvedPhotoEligibleIds),
      )
      images = ChatCurrentImages.extractSlots(
        selectedSlots,
        c.visionMaxBytes,
        c.visionMaxSide,
        c.visionMaxCount,
        c.visionDownloadMaxBytes,
        c.visionMozJpegPath,
      )
      _ = if (dialoguePrep.photoSlots.nonEmpty) {
        val allDesc = dialoguePrep.photoSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
        val pickedDesc =
          if (selectedSlots.isEmpty) "无"
          else selectedSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
        val sentDesc =
          if (images.isEmpty) "无"
          else images.map(i => s"${i.speaker}#${i.slotIndex}").mkString("、")
        logInfo(
          s"看图归属(多线)：触发人=${dialoguePrep.currentSpeaker}，对话图=[$allDesc]，选中=[$pickedDesc]，实际送视觉=[$sentDesc]",
        )
      }
      visionAttribution = ChatFallbackService.formatVisionSlotAttribution(
        dialoguePrep.photoSlots,
        images.iterator.map(_.slotIndex).filter(_ > 0).toSet,
      )
      hasVision = images.nonEmpty
      deepCharCap = if (deepThink || hasVision || searchOn) c.maxCharsRich else c.maxChars
      deepCharBudget = bits.recapMaxChars.map(n => math.max(deepCharCap, n)).getOrElse(deepCharCap)
      multiInstruction = ChatPromptBuilder.buildApprovedLinesInstruction(
        approved,
        lightMaxChars = c.lightReplyMaxChars,
        deepMaxChars = deepCharBudget,
      )
      prompt = ChatPromptBuilder.build(
        persona = c.persona,
        history = hist,
        current = event,
        botSelfId = event.selfId,
        personNote = note,
        personHeaderOverride = bits.socialHeaderOverride,
        expressionHabits = expr,
        jargonHints = jargon,
        focusContext = focus,
        eventMemory = bits.eventMemory,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap,
        personaFacts = facts,
        preferenceMemory = bits.preferenceMemory,
        preferenceHeaderOverride = bits.preferenceHeaderOverride,
        netSenseMemory = bits.netSenseMemory,
        netSenseHeaderOverride = bits.netSenseHeaderOverride,
        webSearch = searchOn,
        vision = hasVision,
        currentTextOverride = Some(dialoguePrep.currentText),
        redactHistoryImages = visionOn,
        replyRules = c.replyRulesPrompt,
        multiLineInstruction = Some(multiInstruction).filter(_.nonEmpty),
        multiLineMode = approved.sizeIs >= 2,
        preferredNamesByQQ = bits.preferredNamesByQQ,
        preparedDialogue = Some(dialoguePrep),
      )
      stallHard = TopicStallTracker.shared.replyHardHint(chat.serialize)
      user = {
        val base =
          if (deepThink) prompt.user + ChatFallbackService.DeepThinkUserHint
          else prompt.user
        val withAttr =
          if (visionAttribution.isEmpty) base
          else s"$base\n\n$visionAttribution"
        if (stallHard.isEmpty) withAttr else s"$withAttr\n\n$stallHard"
      }
      baseTokenBudget =
        if (deepThink) c.reflectMaxTokens
        else if (approved.sizeIs >= 2)
          math.max(c.maxTokensRich, c.maxTokens * approved.size)
        else if (approved.headOption.exists(_.action == LineAction.Light))
          math.min(c.maxTokens, 96)
        else
          ChatFallbackService.tokenBudget(c, rich = hasVision, webSearch = searchOn)
      tokenBudget =
        bits.recapMaxTokens.map(n => math.max(baseTokenBudget, n)).getOrElse(baseTokenBudget)
      (photoSenders, nonPhotoSpeakers) = ImageAttributionGuard.collectSpeakerSets(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        preferredNamesByQQ = visionPreferred,
        photoSlots = dialoguePrep.photoSlots,
      )
      reply <- completeWithAttributionGuard(
        system = prompt.system,
        user = user,
        tokenBudget = tokenBudget,
        webSearch = searchOn,
        images = ChatFallbackService.toLabeledImages(images),
        imageDetail = c.visionDetail,
        deepThink = deepThink,
        photoSenders = photoSenders,
        nonPhotoSpeakers = nonPhotoSpeakers,
      )
      parsedLines = ReplyBubbles.parseMultiLineOutput(reply, approved)
      ownLines = ReplyEcho.recentOwn(history, event.selfId)
      rawBubbles = parsedLines.flatMap { case (item, rawText) =>
        val lineParts = (item.action match {
          case LineAction.Light =>
            ChatFallbackService.formatPlainReply(
              rawText,
              c.lightReplyMaxChars,
              splitInTwo = false,
              maxLines = 1,
              softJunkGuard = false,
            )
          case _ =>
            val maxL = if (approved.sizeIs >= 2) 2 else if (bits.isRecap) 12 else 4
            if (deepThink)
              ChatFallbackService.formatDeepThinkReply(
                rawText,
                deepCharBudget,
                c.splitReplyInTwo,
                maxLines = maxL,
                softJunkGuard = c.softJunkGuard,
              )
            else
              ChatFallbackService.formatPlainReply(
                rawText,
                deepCharBudget,
                c.splitReplyInTwo,
                maxLines = maxL,
                softJunkGuard = c.softJunkGuard,
              )
        }).filterNot(p =>
          ImageAttributionGuard.findMisattributedSpeaker(p, photoSenders, nonPhotoSpeakers).isDefined,
        )
        val lineJoined = lineParts.mkString("\n")
        if (lineParts.isEmpty || ReplyEcho.tooClose(lineJoined, ownLines)) Nil
        else {
          val quotePrefix =
            if (!item.line.isLatest && c.quoteReplyWhenInterleaved && item.line.lastMessageId > 0L)
              s"[CQ:reply,id=${item.line.lastMessageId}] "
            else ""
          lineParts.zipWithIndex.map { case (part, idx) =>
            ChatFallbackService.OutboundBubble(
              outboundText = if (idx == 0) s"$quotePrefix$part" else part,
              plainText = part,
              targetSenderId = item.line.lastSenderId,
            )
          }
        }
      }
      totalCap = if (bits.isRecap) 12 else 4
      bubbles = rawBubbles.take(totalCap)
      cleaned = bubbles.map(_.plainText).mkString("\n")
      emoji <- pickEmoji(cleaned, c)
      firstDelay =
        if (bubbles.isEmpty) 0L
        else if (pace) TypingDelay.millis(bubbles.head.plainText, c.typingCharsPerSec, c.typingMaxMs)
        else 0L
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          ZIO.succeed(logDebug("已有更新的回复，丢掉这轮多线回复"))
        else if (bubbles.isEmpty)
          ZIO.succeed(logDebug("多线生成为空或命中复读，跳过发送"))
        else
          scheduleSend(chat, firstDelay, handoff) {
            deliverMultiLineBubbles(
              event = event,
              chat = chat,
              bubbles = bubbles,
              emoji = emoji,
              placeholder = placeholder,
              justSaid = justSaid,
              engine = engine,
              c = c,
              replyToken = replyToken,
              deepThink = deepThink,
            )
          }
    } yield ()
  }

  private def deliverMultiLineBubbles(
    event: ChatMessage,
    chat: ChatInfo,
    bubbles: List[ChatFallbackService.OutboundBubble],
    emoji: Option[String],
    placeholder: String,
    justSaid: String,
    engine: MemoryEngine,
    c: LLMChatConfig,
    replyToken: Option[ReplyToken],
    deepThink: Boolean,
  ): Task[Unit] = {
    val primarySender = bubbles.lastOption.map(_.targetSenderId).filter(_ > 0L).getOrElse(event.senderId)
    def loop(
      remaining: List[ChatFallbackService.OutboundBubble],
      index: Int,
      sent: List[String],
    ): Task[Unit] =
      remaining match {
        case Nil =>
          val joined = sent.mkString("\n")
          if (sent.isEmpty) ZIO.unit
          else
            ZIO.succeed(TopicStallTracker.shared.noteBotReply(chat.serialize, joined)) *>
              (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize)) else ZIO.unit) *>
              replyGate().recordSpoke(chat, System.currentTimeMillis(), primarySender) *>
              topicShiftSilence.breakSilence(chat.serialize) *>
              engine
                .observeAfterReply(event, justSaid, joined)
                .catchAll { err =>
                  ZIO.succeed(logDebug(s"会话记忆观察失败：${err.getMessage}"))
                }
        case head :: tail =>
          if (!coordinator.stillCurrent(chat.serialize, replyToken))
            ZIO.succeed(logDebug("已有更新的回复，丢掉这句"))
          else {
            val outbound =
              if (tail.isEmpty) emoji.map(e => s"${head.outboundText}\n$e").getOrElse(head.outboundText)
              else head.outboundText
            val sendOne =
              ZIO
                .attempt(event.respond(outbound))
                .flatMap { sentId =>
                  saveBotReply(event, head.plainText, sentId)
                    .catchAll { err =>
                      ZIO.succeed(logDebug(s"记下自己说的话失败：${err.getMessage}")).as(false)
                    }
                    .unit
                } *>
                (if (index == 0)
                   recordReplyPlaceholder(event, placeholder)
                     .catchAll(err => ZIO.succeed(logDebug(s"写入回复占位失败：${err.getMessage}")).as(false))
                     .unit
                 else ZIO.unit)
            val waitNext =
              if (tail.isEmpty) ZIO.unit
              else {
                val waitMs = TypingDelay.millis(tail.head.plainText, c.typingCharsPerSec, c.typingMaxMs)
                ZIO.sleep(Duration.fromMillis(waitMs))
              }
            sendOne *> waitNext *> loop(tail, index + 1, sent :+ head.plainText)
          }
      }
    loop(bubbles, 0, Nil)
  }

  private def completeWithAttributionGuard(
    system: String,
    user: String,
    tokenBudget: Int,
    webSearch: Boolean,
    images: List[OpenAiChatClient.LabeledImage],
    imageDetail: String,
    deepThink: Boolean,
    photoSenders: Set[String],
    nonPhotoSpeakers: Set[String],
  ): Task[String] =
    client
      .completeAttributed(
        system = system,
        user = user,
        maxTokensOverride = Some(tokenBudget),
        webSearch = webSearch,
        images = images,
        imageDetail = imageDetail,
        deepThink = deepThink,
      )
      .flatMap { firstReply =>
        ImageAttributionGuard.findMisattributedSpeaker(firstReply, photoSenders, nonPhotoSpeakers) match {
          case None => ZIO.succeed(firstReply)
          case Some(badWho) =>
            val trueSenders = photoSenders.toList.sorted.mkString("、")
            logWarning(
              s"拦截到图片归属疑似认错：「$badWho」未发图却被说成发图；真发图人=$trueSenders；触发纠偏重写；原句=${firstReply.take(120)}",
            )
            val correction =
              s"\n\n[纠偏] 你上一句错把「$badWho」说成发图人了。实际上发图的只有：$trueSenders，「$badWho」没有发图。请重新回复，只顺着「$badWho」刚说的话或只评图，不要再把图安到「$badWho」头上。"
            client
              .completeAttributed(
                system = system,
                user = user + correction,
                maxTokensOverride = Some(tokenBudget),
                webSearch = webSearch,
                images = images,
                imageDetail = imageDetail,
                deepThink = deepThink,
              )
              .map { retried =>
                ImageAttributionGuard.findMisattributedSpeaker(retried, photoSenders, nonPhotoSpeakers) match {
                  case None => retried
                  case Some(stillBad) =>
                    logWarning(s"纠偏重写后仍错指「$stillBad」发图，丢弃本条回复")
                    ""
                }
              }
              .catchAll { err =>
                ZIO.succeed {
                  logWarning(s"纠偏重写失败（${err.getMessage}），丢弃原疑似认错回复")
                  ""
                }
              }
        }
      }

  private def deliverBubbles(
    event: ChatMessage,
    chat: ChatInfo,
    parts: List[String],
    emoji: Option[String],
    placeholder: String,
    justSaid: String,
    engine: MemoryEngine,
    c: LLMChatConfig,
    replyToken: Option[ReplyToken],
    markLull: Boolean,
    deepThink: Boolean,
  ): Task[Unit] = {
    def loop(remaining: List[String], index: Int, sent: List[String]): Task[Unit] =
      remaining match {
        case Nil =>
          val joined = sent.mkString("\n")
          if (sent.isEmpty) ZIO.unit
          else
            ZIO.succeed(TopicStallTracker.shared.noteBotReply(chat.serialize, joined)) *>
              (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize)) else ZIO.unit) *>
              replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
              topicShiftSilence.breakSilence(chat.serialize) *>
              (if (markLull) replyGate().markLullSpoken(chat) else ZIO.unit) *>
              engine
                .observeAfterReply(event, justSaid, joined)
                .catchAll { err =>
                  ZIO.succeed(logDebug(s"会话记忆观察失败：${err.getMessage}"))
                }
        case head :: tail =>
          if (!coordinator.stillCurrent(chat.serialize, replyToken))
            ZIO.succeed(logDebug("已有更新的回复，丢掉这句"))
          else {
            val outbound =
              if (tail.isEmpty) emoji.map(e => s"$head\n$e").getOrElse(head)
              else head
            val sendOne =
              ZIO
                .attempt(event.respond(outbound))
                .flatMap { sentId =>
                  saveBotReply(event, head, sentId)
                    .catchAll { err =>
                      ZIO.succeed(logDebug(s"记下自己说的话失败：${err.getMessage}")).as(false)
                    }
                    .unit
                } *>
                (if (index == 0)
                   recordReplyPlaceholder(event, placeholder)
                     .catchAll(err => ZIO.succeed(logDebug(s"写入回复占位失败：${err.getMessage}")).as(false))
                     .unit
                 else ZIO.unit)
            val waitNext =
              if (tail.isEmpty) ZIO.unit
              else {
                val waitMs = TypingDelay.millis(tail.head, c.typingCharsPerSec, c.typingMaxMs)
                ZIO.sleep(Duration.fromMillis(waitMs))
              }
            sendOne *> waitNext *> loop(tail, index + 1, sent :+ head)
          }
      }
    loop(parts, 0, Nil)
  }

  private[llm] def loadPersonaFacts(
    queryText: String,
    c: LLMChatConfig,
    recentPlain: Seq[String] = Nil,
  ): Task[String] = {
    val inlineBody = ChatFallbackService.formatInlinePersonaFacts(c.personaFactsText)
    if (
      c.personaFactsInlineMaxChars > 0 &&
      inlineBody.nonEmpty &&
      inlineBody.length <= c.personaFactsInlineMaxChars
    ) ZIO.succeed(inlineBody)
    else if (c.personaFactsTopK <= 0 || c.embeddingModel.isBlank) ZIO.succeed("")
    else {
      val query =
        (recentPlain.takeRight(2).map(_.trim).filter(_.nonEmpty) :+ Option(queryText).getOrElse(""))
          .map(_.trim)
          .filter(_.nonEmpty)
          .mkString("\n")
      if (query.isBlank) ZIO.succeed("")
      else
        embedder
          .embed(query)
          .flatMap { vec =>
            val lit = PgVectorLiteral.fromFloats(vec)
            val maxDist = 1.0 - c.personaFactsMinScore
            PersonaFactsPool.shared.recallByVector(lit, c.personaFactsTopK, maxDist).map { hits =>
              if (hits.isEmpty) ""
              else hits.map(f => s"- $f").mkString("\n")
            }
          }
          .catchAll { err =>
            ZIO.succeed(logDebug(s"详细设定召回失败：${err.getMessage}")).as("")
          }
    }
  }

  private def loadExpressionHabits(chat: ChatInfo, queryText: String, c: LLMChatConfig): Task[String] =
    if (!c.useExpression) ZIO.succeed("")
    else if (c.useVectorExpression && c.embeddingModel.nonEmpty && queryText.nonEmpty) {
      embedder
        .embed(queryText)
        .flatMap { vec =>
          val lit = PgVectorLiteral.fromFloats(vec)
          val maxDist = 1.0 - c.vectorMinScore
          ExpressionJargonPool.shared
            .sampleExpressionHabitsByVector(chat, lit, c.expressionSampleSize, maxDist)
            .flatMap { hit =>
              if (hit.nonEmpty) ZIO.succeed(hit)
              else ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)
            }
        }
        .catchAll { err =>
          ZIO.succeed(logDebug(s"表达向量召回失败，回落采样：${err.getMessage}")) *>
            ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)
        }
    } else ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)

  private def pickEmoji(cleaned: String, c: LLMChatConfig): Task[Option[String]] =
    if (cleaned.isEmpty || !c.appendEmoji) ZIO.succeed(None)
    else if (c.useVectorEmoji && c.embeddingModel.nonEmpty) {
      embedder
        .embed(cleaned)
        .flatMap { vec =>
          val lit = PgVectorLiteral.fromFloats(vec)
          val maxDist = 1.0 - c.vectorMinScore
          SemanticEmojiPool.shared.pickByVector(lit, maxDist).flatMap {
            case some @ Some(_) => ZIO.succeed(some)
            case None => SemanticEmojiPool.shared.pickForText(cleaned)
          }
        }
        .catchAll { err =>
          ZIO.succeed(logDebug(s"表情向量召回失败，回落关键词：${err.getMessage}")) *>
            SemanticEmojiPool.shared.pickForText(cleaned)
        }
    } else SemanticEmojiPool.shared.pickForText(cleaned)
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
    if (messageId <= 0L) ZIO.succeed(None)
    else
      JamContext.messagePool
        .findByMessageId(messageId)
        .orLogDefault("按消息编号查本地记录失败", None)
        .flatMap {
          case some @ Some(_) => ZIO.succeed(some)
          case None =>
            ZIO
              .attemptBlocking {
                Option(JamContext.apiClient).flatMap(_.getMsg(messageId)).map { sm =>
                  MessageRecord(
                    id = 0L,
                    message = sm.rawMessage,
                    messageId = sm.messageId,
                    messageType = sm.messageType,
                    postType = "message",
                    rawMessage = sm.rawMessage,
                    selfId = 0L,
                    senderId = sm.userId,
                    groupId = sm.groupId,
                    senderName = sm.nickname,
                    timestamp = java.time.LocalDateTime.now(),
                  )
                }
              }
              .orLogDefault("按消息编号向协议端补查失败", None)
        }

  val shared: ChatFallbackService = new ChatFallbackService()

  // --- companion 纯工具外移后的转发（公开 API 不变）---
  type ImmediateKind = ChatFallbackTriggers.ImmediateKind
  val ImmediateKind = ChatFallbackTriggers.ImmediateKind

  type VisionImageLine = ChatFallbackVision.VisionImageLine
  val VisionImageLine = ChatFallbackVision.VisionImageLine

  private[llm] def formatInlinePersonaFacts(raw: String): String =
    ChatFallbackSupport.formatInlinePersonaFacts(raw)

  val DeepThinkUserHint: String = ChatFallbackSupport.DeepThinkUserHint
  val AskPlainUserHint: String = ChatFallbackSupport.AskPlainUserHint

  def formatDeepThinkReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] =
    ChatFallbackSupport.formatDeepThinkReply(
      raw,
      maxChars,
      splitInTwo,
      mergeProb,
      nextDouble,
      maxLines,
      softJunkGuard,
    )

  def mentionsCharacterName(message: String, characterName: String): Boolean =
    ChatFallbackTriggers.mentionsCharacterName(message, characterName)

  def startsWithCharacterName(message: String, characterName: String): Boolean =
    ChatFallbackTriggers.startsWithCharacterName(message, characterName)

  def latestIsBotSelf(history: Seq[MessageRecord], selfId: Long): Boolean =
    ChatFallbackSupport.latestIsBotSelf(history, selfId)

  def defaultLookupSenderName(
    chat: ChatInfo,
    senderId: Long,
    socialPool: SocialMemoryPool = SocialMemoryPool.shared,
    messagePool: MessagePool = JamContext.messagePool,
  ): Task[Option[String]] =
    ChatFallbackSupport.defaultLookupSenderName(chat, senderId, socialPool, messagePool)

  def preferredNamesByQQ(
    qqIds: Iterable[Long],
    socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  ): Task[Map[Long, String]] =
    ChatFallbackSupport.preferredNamesByQQ(qqIds, socialPool)

  def senderNameResolver(
    history: Seq[MessageRecord],
    selfId: Long,
    characterName: String,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
  ): Long => Option[String] =
    ChatFallbackSupport.senderNameResolver(history, selfId, characterName, preferredNamesByQQ)

  def isQuoteBotMessage(
    rawMessage: String,
    selfId: Long,
    quotedRecords: Seq[MessageRecord],
  ): Boolean =
    ChatFallbackTriggers.isQuoteBotMessage(rawMessage, selfId, quotedRecords)

  def classifyImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): ImmediateKind =
    ChatFallbackTriggers.classifyImmediateTrigger(event, c, characterName)

  def classifyImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig,
    characterName: String,
    quotedRecords: Seq[MessageRecord],
  ): ImmediateKind =
    ChatFallbackTriggers.classifyImmediateTrigger(event, c, characterName, quotedRecords)

  def formatPlainReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] =
    ChatFallbackSupport.formatPlainReply(
      raw,
      maxChars,
      splitInTwo,
      mergeProb,
      nextDouble,
      maxLines,
      softJunkGuard,
    )

  def tokenBudget(c: LLMChatConfig, rich: Boolean, webSearch: Boolean): Int =
    ChatFallbackSupport.tokenBudget(c, rich, webSearch)

  def visionImageLines(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentSpeaker: String,
    currentText: String,
    history: Seq[VisionImageLine],
  ): List[VisionImageLine] =
    ChatFallbackVision.visionImageLines(visionOn, replyScoped, currentSpeaker, currentText, history)

  def visionImageTexts(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentText: String,
    historyMessages: Seq[String],
  ): List[String] =
    ChatFallbackVision.visionImageTexts(visionOn, replyScoped, currentText, historyMessages)

  def formatVisionAttribution(speakers: Seq[String]): String =
    ChatFallbackVision.formatVisionAttribution(speakers)

  def stripTurnSpeakerPrefix(turn: String): String =
    ChatFallbackVision.stripTurnSpeakerPrefix(turn)

  def collectApprovedPhotoIds(
    approved: Seq[ReplyBudgetEnforcer.ApprovedLine],
    historyNewestFirst: Seq[MessageRecord],
  ): Set[Long] =
    ChatFallbackVision.collectApprovedPhotoIds(approved, historyNewestFirst)

  def looksLikeImageFollowup(text: String): Boolean =
    ChatFallbackVision.looksLikeImageFollowup(text)

  def selectVisionSlots(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentSenderId: Long,
    currentPlainText: String,
    slots: Seq[ChatCurrentImages.PhotoSlot],
    historyNewestFirst: Seq[MessageRecord],
    approvedMessageIds: Option[Set[Long]] = None,
  ): List[ChatCurrentImages.PhotoSlot] =
    ChatFallbackVision.selectVisionSlots(
      visionOn,
      replyScoped,
      currentSenderId,
      currentPlainText,
      slots,
      historyNewestFirst,
      approvedMessageIds,
    )

  def formatVisionSlotAttribution(
    allSlots: Seq[ChatCurrentImages.PhotoSlot],
    downloadedSlotIndices: Set[Int],
  ): String =
    ChatFallbackVision.formatVisionSlotAttribution(allSlots, downloadedSlotIndices)

  def toLabeledImages(images: List[ChatCurrentImages.VisionImage]): List[OpenAiChatClient.LabeledImage] =
    ChatFallbackVision.toLabeledImages(images)

  def visionImageLinesForTurn(
    visionOn: Boolean,
    replyScoped: Boolean,
    event: ChatMessage,
    currentText: String,
    history: Seq[MessageRecord],
    preferredNamesByQQ: Map[Long, String],
  ): List[VisionImageLine] =
    ChatFallbackVision.visionImageLinesForTurn(
      visionOn,
      replyScoped,
      event,
      currentText,
      history,
      preferredNamesByQQ,
    )

  def isImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): Boolean =
    ChatFallbackTriggers.isImmediateTrigger(event, c, characterName)
}
