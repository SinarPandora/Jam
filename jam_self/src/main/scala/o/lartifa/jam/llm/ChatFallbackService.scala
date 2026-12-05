package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate, ReplyGates, Skip}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryEngines}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.pool.{ExpressionJargonPool, JamContext, PersonaFactsPool, PersonNotesPool, SemanticEmojiPool}
import zio.{Duration, Task, ZIO}

/**
 * LLM 闲聊：未命中兜底 + SXDL 软命中改写（含防抖 / Focus 共规划）。
 */
class ChatFallbackService(
  client: OpenAiChatClient = OpenAiChatClient.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  debouncer: ChatDebouncer = ChatDebouncer.shared,
  personNoteLookup: (String, Long) => Task[Option[String]] = (_, _) => ZIO.succeed(None),
  memoryEngine: () => MemoryEngine = () => MemoryEngines.current(),
  replyGate: () => ReplyGate = () => ReplyGates.current(),
  replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict] =
    (event, lull, silence, turn, exclude) =>
      ReplyJudge.decide(
        event,
        lull,
        silenceHint = silence,
        currentText = Option(turn).filter(_.nonEmpty),
        excludeMessageIds = exclude,
      ),
  echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict] =
    (event, hit, exclude) => GroupEchoFollow.decide(event, hit, excludeMessageIds = exclude),
  sessionAllowed: ChatInfo => Boolean = chat => LlmChatSessionGate.isAllowed(chat),
  thinkEnabled: () => Boolean = () => LlmThinkGate.isEnabled,
  characterName: () => String = () => JamConfig.config.name,
  recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]] =
    (event, limit) => JamContext.messagePool.lasts(event, limit, 1),
  lookupMessageById: Long => Task[Option[MessageRecord]] =
    id => ChatFallbackService.defaultLookupMessage(id),
  lookupSenderName: (ChatInfo, Long) => Task[Option[String]] =
    (chat, senderId) => JamContext.messagePool.findLatestSenderName(chat, senderId),
  recordBotReply: (ChatMessage, String) => Task[Boolean] =
    ChatFallbackService.DefaultRecordBotReply,
  recordReplyPlaceholder: (ChatMessage, String) => Task[Boolean] =
    (event, placeholder) => JamContext.messagePool.recordAPlaceholder(event, placeholder),
  observePersonMemory: (ChatMessage, String, String) => Task[Unit] =
    (event, justSaid, joined) => PersonMemoryService.shared.observeAfterReply(event, justSaid, joined),
  recordBotReplyWithId: Option[(ChatMessage, String, Long) => Task[Boolean]] = None,
) {
  private def logDebug(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).debug(msg))
    catch { case _: Throwable => () }
  private def logWarning(msg: => String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[ChatFallbackService]).warning(msg))
    catch { case _: Throwable => () }
  private val bursts = new SenderBurst(debouncer)
  private val coordinator: ReplyCoordinator = new ReplyCoordinator(
    debouncer,
    onAfterThink = pending => scheduleRerunAfterThink(pending),
  )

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
        val handled = expandReplies(event, raw).flatMap { expanded =>
          val observe =
            memoryEngine()
              .observeIncoming(event, expanded)
              .catchAll { err =>
                ZIO.succeed(logDebug(s"记忆旁听失败：${err.getMessage}"))
              }
              .forkDaemon
              .unit
          if (!LlmVisionGate.isEnabled && ChatCurrentImages.containsCqImage(event.message)) {
            // 关看图时不接带图消息，避免模型对着 CQ 瞎猜；旁听仍记下文字
            observe *> ZIO.succeed(logDebug("看图已关，跳过带图消息"))
          } else {
            val triggerKind = classifyTrigger(event, c)
            val immediate = triggerKind != ChatFallbackService.ImmediateKind.None
            val burstKey = SenderBurst.key(chat.serialize, event.senderId)
            val shortHail =
              event.isInstanceOf[GroupMessage] &&
                immediate &&
                c.shortImmediateWaitMs > 0 &&
                SenderBurst.isShortImmediateHail(expanded, event.selfId, characterName())
            TopicStallTracker.shared.noteHuman(chat.serialize, expanded)
            val decided =
              observe *>
                coordinator.noteHuman(chat.serialize) *>
                replyGate().noteHumanMessage(chat) *>
                bursts.cancelOthersInChat(chat.serialize, event.senderId) *>
                (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
                 else ZIO.succeed(false)).flatMap {
                  case true =>
                    (if (immediate && !shortHail) bursts.cancel(burstKey) else ZIO.unit) *>
                      ZIO.succeed(logDebug("思考进行中，暂缓后续回复，待思考结束后重跑何时回复"))
                  case false =>
                    if (immediate && !shortHail)
                      bursts.cancel(burstKey) *>
                        runImmediatePath(
                          event,
                          chat,
                          c,
                          expanded,
                          Set(event.messageId),
                          respectJudgeSkip = triggerKind == ChatFallbackService.ImmediateKind.NameOnly,
                        )
                    else if (c.burstMs <= 0 && !shortHail && !bursts.hasPending(burstKey))
                      judgeThenReply(event, chat, c, expanded, Set(event.messageId))
                    else {
                      val firstMs = if (shortHail) c.shortImmediateWaitMs else c.burstMs
                      val continueMs =
                        if (shortHail) c.shortImmediateWaitMs else c.burstContinueMs
                      val maxMs =
                        if (shortHail) c.shortImmediateWaitMs * 3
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
                        expandReplies(last, joined).flatMap { joinedExpanded =>
                          val lastKind = classifyTrigger(last, c)
                          if (wasImmediate || lastKind != ChatFallbackService.ImmediateKind.None)
                            runImmediatePath(
                              last,
                              chat,
                              c,
                              joinedExpanded,
                              ids,
                              respectJudgeSkip = lastKind == ChatFallbackService.ImmediateKind.NameOnly,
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
        else if (!LlmVisionGate.isEnabled && ChatCurrentImages.containsCqImage(event.message)) {
          ZIO.succeed(logDebug("看图已关，跳过带图消息的 SXDL 改写"))
        } else {
          val immediate = shouldReplyImmediately(event, c)
          (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
           else ZIO.succeed(false)).flatMap {
            case true =>
              ZIO.succeed(logDebug("思考进行中，暂缓 SXDL 软命中改写，待思考结束后重跑何时回复"))
            case false =>
              val delay = if (immediate) 0L else c.debounceMs.toLong
              val work =
                (if (c.waitForThink) coordinator.deferDuringThink(chat.serialize, event, immediate)
                 else ZIO.succeed(false))
                  .flatMap {
                    case true =>
                      ZIO.succeed(logDebug("思考进行中，暂缓 SXDL 软命中改写，待思考结束后重跑何时回复"))
                    case false =>
                      runReply(event, c, sxdlReference = ref)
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

  private def shouldReplyImmediately(event: ChatMessage, c: LlmChatConfig): Boolean =
    ChatFallbackService.isImmediateTrigger(event, c, characterName())

  private def classifyTrigger(event: ChatMessage, c: LlmChatConfig): ChatFallbackService.ImmediateKind =
    ChatFallbackService.classifyImmediateTrigger(event, c, characterName())

  /**
   * 把 [CQ:reply] 换成被引用正文、[CQ:at] 换成 @人名；引用与正文换行隔开。
   * 查不到引用就原样留下；查不到人名则用 @QQ号。
   */
  private def expandReplies(event: ChatMessage, text: String): Task[String] = {
    val chat = ChatInfo(event)
    val src = Option(text).getOrElse("")
    if (src.isEmpty) ZIO.succeed(src)
    else {
      val replyIds = ReplyExpand.extractIds(src)
      val atIds = ReplyExpand.extractAtQqIds(src)
      if (replyIds.isEmpty && atIds.isEmpty) ZIO.succeed(src)
      else {
        val charName = characterName()
        for {
          replyPairs <- ZIO.foreach(replyIds)(id => lookupMessageById(id).map(id -> _))
          foundById = replyPairs.toMap
          fromReplies =
            replyPairs.iterator.collect {
              case (_, Some(record)) =>
                val who = Option(record.senderName).map(_.trim).filter(_.nonEmpty).getOrElse("")
                if (who.nonEmpty) Some(record.senderId -> who) else None
            }.flatten.toMap
          unknown = atIds.filter(id => id > 0 && id != event.selfId && !fromReplies.contains(id))
          lookedUp <- ZIO.foreach(unknown)(id => lookupSenderName(chat, id).map(id -> _))
        } yield {
          val fromDb = lookedUp.iterator.collect { case (id, Some(name)) => id -> name }.toMap
          val nameOf: Long => Option[String] = { id =>
            if (id == event.selfId && charName.nonEmpty) Some(charName)
            else fromReplies.get(id).orElse(fromDb.get(id))
          }
          ReplyExpand.expandForChat(
            src,
            id =>
              foundById.get(id).flatten.map { record =>
                val who =
                  Option(record.senderName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${record.senderId}")
                ReplyExpand.formatQuote(who, Option(record.message).getOrElse(""))
              },
            nameOf,
          )
        }
      }
    }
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
      .foreach(missingIds)(id => lookupMessageById(id).catchAll(_ => ZIO.succeed(None)).map(id -> _))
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
                        Option(q.senderName)
                          .map(_.trim)
                          .filter(_.nonEmpty)
                          .orElse(nameOf(q.senderId))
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
    c: LlmChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    respectJudgeSkip: Boolean = false,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    asideHint(event, chat, c).flatMap { hint =>
      judged(event, chat, lull = false, turnText, excludeIds, hint).flatMap { verdict =>
        if (respectJudgeSkip && verdict == Verdict.Skip)
          ZIO.succeed(logDebug("仅提名字，裁判判定不回"))
        else {
          // 直接点名时即使裁判 Skip 也按短回复应一声
          val effective = if (verdict == Verdict.Skip) Verdict.Short else verdict
          val deep = useDeepThink(effective, chatKey, immediate = true, c)
          coordinator.tryBeginImmediate(chatKey, isDeep = deep, waitForThink = c.waitForThink).flatMap {
            case Some(token) =>
              forkReply(
                event,
                chat,
                c,
                turnText,
                excludeIds,
                pace = false,
                token = token,
                deepThink = deep,
              )
            case None =>
              coordinator.deferDuringThink(chatKey, event, immediate = true).unit
          }
        }
      }
    }
  }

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
    else if (!LlmVisionGate.isEnabled && ChatCurrentImages.containsCqImage(event.message)) ZIO.unit
    else {
      val raw = Option(event.message).getOrElse("")
      expandReplies(event, raw).flatMap { text =>
        val kind = classifyTrigger(event, c)
        if (pending.hasImmediate || kind != ChatFallbackService.ImmediateKind.None)
          runImmediatePath(
            event,
            chat,
            c,
            text,
            Set(event.messageId),
            respectJudgeSkip = kind == ChatFallbackService.ImmediateKind.NameOnly,
          )
        else
          judgeThenReply(event, chat, c, text, Set(event.messageId), skipGate = true)
      }
    }
  }

  /** 非立即消息：先过门禁和裁判；确定要回后才按策略占住这一轮，不让无关闲聊先打断旧回复。 */
  private def judgeThenReply(
    event: ChatMessage,
    chat: ChatInfo,
    c: LlmChatConfig,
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
          if (c.replyInterruptMode == LlmChatConfig.ReplyInterruptImmediateOnly) coordinator.isBusy(chatKey)
          else ZIO.succeed(false)
        skipIfBusy.flatMap {
          case true =>
            ZIO.succeed(logDebug("当前已有回复在生成或待发，跳过这句"))
          case false =>
            // 群复读跟读与接话裁判互斥：同文路径只走跟/不跟，不回落闲聊
            maybeEchoFollow(event, chat, c, excludeIds, skipGate).flatMap {
              case true  => ZIO.unit
              case false =>
                (if (skipGate) ZIO.succeed(Engage)
                 else replyGate().decide(event, chat, System.currentTimeMillis())).flatMap {
                  case Skip(reason) =>
                    ZIO.succeed(logDebug(s"LLM 闲聊门禁跳过：$reason"))
                  case Engage =>
                    asideHint(event, chat, c).flatMap { hint =>
                      judged(
                        event,
                        chat,
                        lull = false,
                        turnText,
                        excludeIds,
                        hint,
                        attachMemoryHint = true,
                      ).flatMap {
                        case Verdict.Skip =>
                          ZIO.succeed(logDebug("接话裁判：不回"))
                        case verdict =>
                          val deep = useDeepThink(verdict, chatKey, immediate = false, c)
                          coordinator
                            .tryBeginNormal(chatKey, c.replyInterruptMode, isDeep = deep, waitForThink = c.waitForThink)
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
                                  turnText,
                                  excludeIds,
                                  pace = true,
                                  token = token,
                                  deepThink = deep,
                                )
                            }
                      }
                    }
                }
            }
        }
    }
  }

  /**
   * 尝试走群复读跟读支路。
   * @return true 表示本条已由跟读路径处理完毕（含静默），调用方勿再跑接话裁判。
   */
  private def maybeEchoFollow(
    event: ChatMessage,
    chat: ChatInfo,
    c: LlmChatConfig,
    excludeIds: Set[Long],
    skipGate: Boolean,
  ): Task[Boolean] = {
    if (!c.echoFollowEnabled || !event.isInstanceOf[GroupMessage]) ZIO.succeed(false)
    else {
      val raw = Option(event.message).getOrElse("")
      recentHistory(event, math.max(8, c.echoFollowMinHumans + 4)).flatMap { hist =>
        GroupEchoFollow.classify(event, hist, raw, c) match {
          case None =>
            ZIO.succeed(false)
          case Some(Left(())) =>
            ZIO.succeed(logDebug("群复读硬过滤未过，静默")).as(true)
          case Some(Right(hit)) =>
            (if (skipGate) ZIO.succeed(Engage)
             else replyGate().decide(event, chat, System.currentTimeMillis())).flatMap {
              case Skip(reason) =>
                ZIO.succeed(logDebug(s"群复读门禁跳过：$reason")).as(true)
              case Engage =>
                echoFollowJudge(event, hit, excludeIds).flatMap {
                  case GroupEchoFollow.Verdict.Skip =>
                    ZIO.succeed(logDebug("群复读判定：不跟")).as(true)
                  case GroupEchoFollow.Verdict.Follow =>
                    sendEchoFollow(event, chat, c, hit.text).as(true)
                }
            }
        }
      }
    }
  }

  /** 原样旁路发出跟读文案：不过 ReplyEcho、不经闲聊生成；成功记开口。 */
  private def sendEchoFollow(
    event: ChatMessage,
    chat: ChatInfo,
    c: LlmChatConfig,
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
                    ZIO.succeed(TopicStallTracker.shared.noteBotReply(chatKey, text)) *>
                    ZIO.succeed(logDebug(s"群复读已跟：${text.take(40)}"))
              }
            }
            .catchAllCause { cause =>
              ZIO.succeed(logWarning(s"群复读跟发失败：${cause.prettyPrint.take(800)}"))
            }
      }
  }

  private def asideHint(event: ChatMessage, chat: ChatInfo, c: LlmChatConfig): Task[String] =
    if (c.attentionMs <= 0) ZIO.succeed("")
    else
      replyGate().lastReplied(chat).map { case (sender, at) =>
        ReplyJudge.asideLine(sender, event.senderId, at, System.currentTimeMillis(), c.attentionMs)
      }

  private def forkReply(
    event: ChatMessage,
    chat: ChatInfo,
    c: LlmChatConfig,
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
            )
        }
        .catchAllCause { cause =>
          ZIO.succeed(logWarning(s"LLM 闲聊兜底失败：${cause.prettyPrint.take(800)}"))
        }
    debouncer.schedule(workKey, 0L)(work)
  }

  private def useDeepThink(
    verdict: Verdict,
    chatKey: String,
    immediate: Boolean,
    c: LlmChatConfig,
  ): Boolean =
    if (verdict != Verdict.Deep || !thinkEnabled()) false
    else if (!immediate && ReplyThinkStats.inCooldown(chatKey, c.thinkCooldownMs)) {
      logDebug(s"会话 $chatKey 认真思考冷却中，降级为普通短回复")
      false
    } else true

  private def judged(
    event: ChatMessage,
    chat: ChatInfo,
    lull: Boolean,
    turnText: String,
    excludeIds: Set[Long],
    extraHint: String,
    attachMemoryHint: Boolean = false,
  ): Task[Verdict] =
    replyGate().humanSilence(chat).flatMap { case (n, ever) =>
      val baseSilence =
        Seq(ReplyJudge.silenceLine(n, ever), extraHint).map(_.trim).filter(_.nonEmpty).mkString("\n")
      val hintEffect: Task[String] =
        if (!attachMemoryHint) ZIO.succeed("")
        else
          memoryEngine()
            .buildJudgeHint(chat, event, recentLines = Nil, currentText = turnText)
            .catchAll(_ => ZIO.succeed(""))
      hintEffect.flatMap { memoryHint =>
        val silence =
          Seq(baseSilence, memoryHint).map(_.trim).filter(_.nonEmpty).mkString("\n")
        replyJudge(event, lull, silence, turnText, excludeIds)
      }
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

  /** 与闲聊防抖不同键，避免互相取消。从本条人类消息起算。 */
  private def armLull(event: ChatMessage, chat: ChatInfo, c: LlmChatConfig): Task[Unit] =
    if (c.lullMs <= 0) ZIO.unit
    else
      debouncer.schedule(s"lull:${chat.serialize}", c.lullMs) {
        runLull(event).catchAll { err =>
          ZIO.succeed(logDebug(s"静音补话失败：${err.getMessage}"))
        }
      }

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
          replyGate().lullAlreadySpoken(chat).flatMap {
            case true =>
              ZIO.succeed(logDebug("静音补话已用过"))
            case false =>
              // 到期时最近一条必须是人类；若已是自己说过的话，本轮机会作废并占名额
              recentHistory(event, math.max(1, c.contextSize)).flatMap { hist =>
                if (ChatFallbackService.latestIsBotSelf(hist, event.selfId))
                  replyGate().markLullSpoken(chat) *>
                    ZIO.succeed(logDebug("静音到期时最近一条是自己，机会作废"))
                else
                  replyGate().decide(event, chat, System.currentTimeMillis()).flatMap {
                    case Skip(reason) =>
                      // 门禁结论也算本轮用过，占名额不重开
                      replyGate().markLullSpoken(chat) *>
                        ZIO.succeed(logDebug(s"静音补话门禁跳过：$reason"))
                    case Engage =>
                      coordinator.snapshotForLull(chatKey).flatMap { case (seenGen, seenHuman) =>
                        expandReplies(event, Option(event.message).getOrElse("")).flatMap { text =>
                          judged(
                            event,
                            chat,
                            lull = true,
                            text,
                            Set(event.messageId),
                            "",
                            attachMemoryHint = true,
                          ).flatMap { verdict =>
                            // 裁判跑完（含 Skip）即占名额；本轮不再补判
                            replyGate().markLullSpoken(chat) *> {
                              verdict match {
                                case Verdict.Skip =>
                                  ZIO.succeed(logDebug("静音裁判：不回"))
                                case _ =>
                                  val deep = useDeepThink(verdict, chatKey, immediate = false, c)
                                  coordinator.tryBeginLull(chatKey, seenGen, seenHuman, isDeep = deep).flatMap {
                                    case None =>
                                      ZIO.succeed(logDebug("静音补话期间已有新动静，跳过"))
                                    case Some(token) =>
                                      coordinator.runWithRelease(chatKey, Some(token)) { handoff =>
                                        runReply(
                                          event,
                                          c,
                                          sxdlReference = "",
                                          turnText = Some(text),
                                          pace = true,
                                          replyToken = Some(token),
                                          handoff = Some(handoff),
                                          markLull = true,
                                          deepThink = deep,
                                        )
                                      }
                                  }
                              }
                            }
                          }
                        }
                      }
                  }
              }
          }
      }
  }

  private def runFocusCoplan(
    event: ChatMessage,
    chat: ChatInfo,
    members: List[ChatInfo],
    c: LlmChatConfig,
    turnText: Option[String] = None,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    deepThink: Boolean = false,
  ): Task[Unit] = {
    val rawTrigger = turnText.getOrElse(Option(event.message).getOrElse(""))
    for {
      triggerText <- expandReplies(event, rawTrigger)
      _ <- maybeLearnJargon(chat, triggerText, c)
      ctx <- FocusCoplan.gatherMemberContext(members, math.max(c.focusContextSize, 1))
      shownTrigger =
        if (LlmVisionGate.isEnabled) ChatCurrentImages.redactCqImages(triggerText)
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
        if (LlmVisionGate.isEnabled)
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
              webSearch = LlmWebSearchGate.isEnabled,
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
        webSearch = LlmWebSearchGate.isEnabled,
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
                (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize))
                 else ZIO.unit)
          }
        }
    } yield ()
  }

  private def runReply(
    event: ChatMessage,
    c: LlmChatConfig,
    sxdlReference: String,
    turnText: Option[String] = None,
    excludeIds: Set[Long] = Set.empty,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    markLull: Boolean = false,
    deepThink: Boolean = false,
  ): Task[Unit] = {
    val chat = ChatInfo(event)
    val rawCurrent = turnText.getOrElse(Option(event.message).getOrElse(""))
    val placeholder = if (sxdlReference.nonEmpty) "SXDL改写" else "LLM闲聊兜底"
    // 有明确引用时，看图只带本轮（展开后已含引用里的图），不把旁边无关历史图塞进去
    val replyScopedVision =
      ReplyExpand.containsReply(Option(event.message).getOrElse("")) ||
        ReplyExpand.containsReply(rawCurrent)
    for {
      currentText <- expandReplies(event, rawCurrent)
      _ <- maybeLearnJargon(chat, currentText, c)
      engine = memoryEngine()
      ctxSize = engine.dialogueContextSize
      // 多取一些，滤掉占位脏行与合并连发气泡后仍尽量凑满引擎窗长
      history <- recentHistory(event, math.min(200, ctxSize * 3 + 8)).catchAll(_ => ZIO.succeed(Seq.empty))
      dropIds = excludeIds + event.messageId
      cleanHistory = ChatPromptBuilder.forPrompt(history.filterNot(record => dropIds.contains(record.messageId)))
      collapsedHistory = ChatPromptBuilder.collapseConsecutiveBotTurns(cleanHistory, event.selfId)
      histRaw = collapsedHistory.take(ctxSize)
      nameOf = ChatFallbackService.senderNameResolver(cleanHistory, event.selfId, characterName())
      hist <- expandHistoryRecords(histRaw, history, nameOf, event.selfId)
      visionOn = LlmVisionGate.isEnabled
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
      note <-
        if (engine.handlesSocialMemory) ZIO.succeed(bits.socialMemory)
        else personNoteLookup(chat.chatType, event.senderId)
      eventMem = bits.eventMemory
      expr <- loadExpressionHabits(chat, currentText, c)
      facts <- loadPersonaFacts(
        currentText,
        c,
        recentPlain = hist.take(2).reverse.map(r => Option(r.message).getOrElse("")),
      )
      // topic_card + 网感开启时改走 MemoryPromptBits.netSenseMemory，停掉旧黑话双通道
      jargon <-
        if (usesComNetSense(c)) ZIO.succeed("")
        else if (c.useJargon)
          ExpressionJargonPool.shared.matchJargonHints(
            chat,
            hist.map(_.message) :+ currentText,
          )
        else ZIO.succeed("")
      focus <- FocusGroups.siblingContextBlock(chat, c.focusGroups, c.focusContextSize)
      searchOn = LlmWebSearchGate.isEnabled
      imageTexts = ChatFallbackService.visionImageTexts(
        visionOn = visionOn,
        replyScoped = replyScopedVision,
        currentText = currentText,
        historyMessages = hist.iterator.map(record => Option(record.message).getOrElse("")).toSeq,
      )
      images =
        ChatCurrentImages.extractAll(
          imageTexts,
          c.visionMaxBytes,
          c.visionMaxSide,
          c.visionMaxCount,
          c.visionDownloadMaxBytes,
          c.visionMozJpegPath,
        )
      hasVision = images.nonEmpty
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
        eventMemory = eventMem,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap,
        personaFacts = facts,
        preferenceMemory = bits.preferenceMemory,
        preferenceHeaderOverride = bits.preferenceHeaderOverride,
        netSenseMemory = bits.netSenseMemory,
        netSenseHeaderOverride = bits.netSenseHeaderOverride,
        webSearch = searchOn,
        vision = hasVision,
        currentTextOverride = Some(justSaid),
        sxdlReference = sxdlReference,
        redactHistoryImages = visionOn,
        replyRules = c.replyRulesPrompt,
      )
      stallHard = TopicStallTracker.shared.replyHardHint(chat.serialize)
      banterHint =
        if (event.isInstanceOf[GroupMessage])
          ChatFallbackService.banterCooldownHint(collapsedHistory, event.selfId)
        else ""
      user = {
        val base =
          if (deepThink) prompt.user + ChatFallbackService.DeepThinkUserHint
          else prompt.user
        Seq(base, banterHint, stallHard).filter(_.nonEmpty).mkString("\n\n")
      }
      richReply = shouldReplyImmediately(event, c) || hasVision
      baseTokenBudget =
        if (deepThink) c.reflectMaxTokens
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
        if (deepThink || richReply || searchOn) c.maxCharsRich
        else c.maxChars
      charBudget =
        bits.recapMaxChars.map(n => math.max(baseCharBudget, n)).getOrElse(baseCharBudget)
      reply <- client.complete(
        prompt.system,
        user,
        maxTokensOverride = Some(tokenBudget),
        webSearch = searchOn,
        images = images.map(_.dataUrl),
        imageDetail = c.visionDetail,
        deepThink = deepThink,
      )
      maxLines = if (bits.isRecap) 12 else 4
      parts =
        if (deepThink)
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
            softJunkGuard = c.softJunkGuard,
          )
      cleaned = parts.mkString("\n")
      ownLines = ReplyEcho.recentOwn(history, event.selfId)
      emoji <- pickEmoji(cleaned, c)
      firstDelay =
        if (parts.isEmpty) 0L
        else if (pace && !shouldReplyImmediately(event, c))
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
              deepThink = deepThink,
            )
          }
    } yield ()
  }

  private def deliverBubbles(
    event: ChatMessage,
    chat: ChatInfo,
    parts: List[String],
    emoji: Option[String],
    placeholder: String,
    justSaid: String,
    engine: MemoryEngine,
    c: LlmChatConfig,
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
              (if (markLull) replyGate().markLullSpoken(chat) else ZIO.unit) *>
              (if (engine.handlesSocialMemory) ZIO.unit
               else
                 observePersonMemory(event, justSaid, joined)
                   .catchAll { err =>
                     ZIO.succeed(logDebug(s"人物记忆观察失败：${err.getMessage}"))
                   }) *>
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

  private def usesComNetSense(c: LlmChatConfig): Boolean =
    c.memoryEngine == "topic_card" && c.topicCard.netSense.enabled

  private def maybeLearnJargon(chat: ChatInfo, text: String, c: LlmChatConfig): Task[Unit] =
    // topic_card + 网感开启时由 NetSense 快车道写入新表，不再写旧 jargon_terms
    if (usesComNetSense(c) || !c.autoLearnJargon || !c.useJargon) ZIO.unit
    else
      JargonAutoLearn.extract(text) match {
        case None => ZIO.unit
        case Some(learned) =>
          ExpressionJargonPool.shared
            .addJargon(chat, learned.term, learned.meaning)
            .catchAll { err =>
              ZIO.succeed(logDebug(s"黑话自学习失败：${err.getMessage}"))
            }
      }

  private[llm] def loadPersonaFacts(
    queryText: String,
    c: LlmChatConfig,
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

  private def loadExpressionHabits(chat: ChatInfo, queryText: String, c: LlmChatConfig): Task[String] =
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

  private def pickEmoji(cleaned: String, c: LlmChatConfig): Task[Option[String]] =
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
  private[llm] val DefaultRecordBotReply: (ChatMessage, String) => Task[Boolean] =
    (event, text) => JamContext.messagePool.recordBotSaid(event, text)

  def defaultLookupMessage(messageId: Long): Task[Option[MessageRecord]] =
    if (messageId <= 0L) ZIO.succeed(None)
    else
      JamContext.messagePool
        .findByMessageId(messageId)
        .catchAll(_ => ZIO.succeed(None))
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
              .catchAll(_ => ZIO.succeed(None))
        }

  /** 最近 2 分钟内在同一群里已经连续接过 >= 3 轮时，提醒模型别被群友起哄逗着打转。 */
  private[llm] def banterCooldownHint(
    collapsedHistory: Seq[MessageRecord],
    botSelfId: Long,
    now: java.time.LocalDateTime = java.time.LocalDateTime.now(),
  ): String = {
    if (botSelfId <= 0L) ""
    else {
      val cutoff = now.minusSeconds(120L)
      val recentBotTurns =
        collapsedHistory
          .takeWhile(r => Option(r.timestamp).exists(!_.isBefore(cutoff)))
          .count(r => r.senderId == botSelfId && !ChatPromptBuilder.isPlaceholder(r))
      if (recentBotTurns >= 3)
        "（提示：最近两分钟你已经在这个群连回了好几轮。如果群友只是反复起哄、互相甩锅逗你玩，别老实顺着字面认账，可以一句话看穿敷衍过去或直接收尾。）"
      else ""
    }
  }

  val shared: ChatFallbackService = new ChatFallbackService(
    personNoteLookup = (_, senderId) => PersonNotesPool.shared.getNote(senderId),
  )

  /** 与 PersonaFactsSync 相同的切行规则，供短设定常驻注入。 */
  private[llm] def formatInlinePersonaFacts(raw: String): String =
    Option(raw)
      .getOrElse("")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(_.startsWith("#"))
      .filterNot(line => line.startsWith("【") && line.endsWith("】"))
      .map(_.take(400))
      .toSeq
      .distinct
      .map(line => s"- $line")
      .mkString("\n")

  /**
   * 认真思考轮追加在 user 末尾：心里可以想透，嘴上仍要像人设短聊。
   * 旧文曾写「不受平时简短限制、展开说透」，会冲走人设与回复风格（大白饭问题）。
   */
  val DeepThinkUserHint: String =
    """
      |先分清是谁在问什么。这轮可以在心里认真想，但说出来仍要像系统人设和回复风格里的你：短、口语、一次只接一个话题。
      |不要写成说明文或设定说明书；不要辩解自己是不是某个模型；群友对人设的评论可以嘴硬接梗，不要改写你是谁。
      |不要写出思考过程。""".stripMargin

  /** 剥掉思考标记后，按普通闲聊同样的字数与呼吸切分发出。 */
  def formatDeepThinkReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] =
    formatPlainReply(
      ReplyBubbles.stripThinking(raw),
      maxChars,
      splitInTwo,
      mergeProb,
      nextDouble,
      maxLines,
      softJunkGuard = softJunkGuard,
    )

  /**
   * 消息里点到角色名（character.name）时，与 @机器人 一样视为点名。
   * 空名不命中；子串匹配（「艾尔菲斯你看」也算）。
   */
  def mentionsCharacterName(message: String, characterName: String): Boolean = {
    val name = Option(characterName).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if (name.isEmpty) false
    else Option(message).exists(_.contains(name))
  }

  /**
   * 去前导空白后，角色名是否在消息首位（「艾尔菲斯，…」算直接叫她）。
   */
  def startsWithCharacterName(message: String, characterName: String): Boolean = {
    val name = Option(characterName).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if (name.isEmpty) false
    else {
      val stripped = Option(message).map(_.replaceFirst("^\\s+", "")).getOrElse("")
      stripped.startsWith(name)
    }
  }

  /** 点名立刻回的分级：直接叫她 / 仅提名字 / 不当点名。 */
  sealed trait ImmediateKind
  object ImmediateKind {
    case object Direct extends ImmediateKind
    case object NameOnly extends ImmediateKind
    case object None extends ImmediateKind
  }

  /**
   * 静音到期时看最近一条可进上下文的消息是不是自己：
   * 是 → 本轮冷场机会作废；跳过占位行。
   */
  def latestIsBotSelf(history: Seq[MessageRecord], selfId: Long): Boolean =
    ChatPromptBuilder
      .forPrompt(history)
      .headOption
      .exists(r => selfId > 0 && r.senderId == selfId)

  /**
   * 从近期消息记录拼 QQ→称呼；机器人自己用角色名。
   */
  def senderNameResolver(
    history: Seq[MessageRecord],
    selfId: Long,
    characterName: String,
  ): Long => Option[String] = {
    val fromHist =
      history.iterator
        .flatMap { r =>
          val who = Option(r.senderName).map(_.trim).filter(_.nonEmpty)
          who.map(r.senderId -> _)
        }
        .toMap
    val selfName = Option(characterName).map(_.trim).filter(_.nonEmpty)
    (id: Long) =>
      if (selfId > 0 && id == selfId) selfName.orElse(fromHist.get(id))
      else fromHist.get(id)
  }

  /**
   * 立刻回分级：
   * - Direct：私聊；正文 `@机器人`；或去空白后角色名在消息首位
   * - NameOnly：句中提角色名、非句首、且没有 `@别人`（可尊裁判 Skip）
   * - None：普通群聊；或 `@别人` 时顺带提名字
   */
  def classifyImmediateTrigger(
    event: ChatMessage,
    c: LlmChatConfig = LlmChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): ImmediateKind = {
    val isPrivate = event.isInstanceOf[PrivateMessage]
    val msg = Option(event.message).getOrElse("")
    val atBot = ReplyExpand.containsAtBot(msg, event.selfId)
    val atOthers = ReplyExpand.atsOthersNotBot(msg, event.selfId)
    val nameAtStart = startsWithCharacterName(msg, characterName)
    val nameHit = mentionsCharacterName(msg, characterName)
    if (c.immediateOnPrivate && isPrivate) ImmediateKind.Direct
    else if (c.immediateOnAt && atBot) ImmediateKind.Direct
    else if (c.immediateOnAt && nameAtStart) ImmediateKind.Direct
    else if (c.immediateOnAt && nameHit && !atOthers) ImmediateKind.NameOnly
    else ImmediateKind.None
  }

  /** 普通闲聊回复后处理：整理空白 → 按 maxChars 截断 → 可选按标点切句并概率两两合并 → 去掉每句结尾标点。 */
  def formatPlainReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] = {
    val body =
      Option(raw)
        .getOrElse("")
        .linesIterator
        .map(_.trim)
        .filter(_.nonEmpty)
        .take(math.max(1, maxLines))
        .mkString("\n")
    val one = ReplyBubbles.clipAtSentence(body, maxChars)
    if (one.isEmpty) Nil
    else {
      val parts =
        if (splitInTwo) ReplyBubbles.splitWithBreathing(one, mergeProb, nextDouble)
        else List(one)
      val cleaned =
        parts.map(ReplyBubbles.stripTrailingPunctuation).filter(_.nonEmpty)
      // 毛肚问题：碎成多条无意义短气泡时换成可读兜底（可用 soft_junk_guard 关掉）
      if (softJunkGuard) ReplyBubbles.guardTinyJunkParts(cleaned) else cleaned
    }
  }

  /** 短接用 maxTokens；点名 / 带图用 maxTokensRich；搜索至少 max(maxTokensRich, 240)。 */
  def tokenBudget(c: LlmChatConfig, rich: Boolean, webSearch: Boolean): Int = {
    val base = if (rich) math.max(c.maxTokens, c.maxTokensRich) else c.maxTokens
    if (webSearch) math.max(base, math.max(c.maxTokensRich, 240)) else base
  }

  /**
   * 看图取哪些正文：有明确引用时只看本轮（展开后含引用里的图）；
   * 否则当前这句优先，再带最近历史（上一条是图、这一条是字也能看图）。
   * 文字历史始终另带，不在这里砍。
   */
  def visionImageTexts(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentText: String,
    historyMessages: Seq[String],
  ): List[String] =
    if (!visionOn) Nil
    else if (replyScoped) List(currentText)
    else currentText :: historyMessages.toList

  /**
   * 私聊 / @机器人 / 句首叫名 / 句中提名字（且没 @ 别人）→ 走立刻回通道。
   * 句首叫名与 @机器人 同属 Direct（裁判 Skip 也要应一声）。
   * `@别人` 同时提名字不算点名，改走普通裁判。
   * SXDL 软命中无参考文案时，调用方可用此判断是否回落 LLM 兜底，避免点名静默。
   */
  def isImmediateTrigger(
    event: ChatMessage,
    c: LlmChatConfig = LlmChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): Boolean =
    classifyImmediateTrigger(event, c, characterName) != ImmediateKind.None
}
