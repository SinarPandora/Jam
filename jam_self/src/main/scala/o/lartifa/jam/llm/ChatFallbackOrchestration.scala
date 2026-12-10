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
 * 入站调度：replyAsk / maybeReply / SXDL 改写与立刻回分级。
 */
private[llm] trait ChatFallbackOrchestration { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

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

  protected def shouldReplyImmediately(
    event: ChatMessage,
    c: LLMChatConfig,
    quotedRecords: Seq[MessageRecord] = Nil,
  ): Boolean =
    ChatFallbackService.classifyImmediateTrigger(event, c, characterName(), quotedRecords) !=
      ChatFallbackService.ImmediateKind.None

  protected def classifyTrigger(
    event: ChatMessage,
    c: LLMChatConfig,
    quotedRecords: Seq[MessageRecord] = Nil,
  ): ChatFallbackService.ImmediateKind =
    ChatFallbackService.classifyImmediateTrigger(event, c, characterName(), quotedRecords)
}
