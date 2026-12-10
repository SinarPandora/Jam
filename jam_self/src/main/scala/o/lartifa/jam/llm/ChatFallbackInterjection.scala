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
 * 插话窗口、候选线、跟读、冷场闹钟。
 */
private[llm] trait ChatFallbackInterjection { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>
  protected def runInterjectionCycle(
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

  protected def buildCandidateLines(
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

  protected def forkMultiLineReply(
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
  protected def judgeThenReply(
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
  protected def sendEchoFollow(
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

  protected def asideHint(event: ChatMessage, chat: ChatInfo, c: LLMChatConfig): Task[String] =
    if (c.attentionMs <= 0) ZIO.succeed("")
    else
      replyGate().lastReplied(chat).map { case (sender, at) =>
        ReplyJudge.asideLine(sender, event.senderId, at, System.currentTimeMillis(), c.attentionMs)
      }

  protected def forkReply(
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

  protected def scheduleSend(
    chat: ChatInfo,
    delayMs: Long,
    handoff: Option[ReplySendHandoff],
  )(effect: Task[Unit]): Task[Unit] =
    handoff match {
      case Some(h) => h.scheduleSend(debouncer, delayMs)(effect)
      case None    => debouncer.schedule(coordinator.sendKey(chat.serialize), delayMs)(effect)
    }

  /** 调度：冷场闹钟（与主路径防抖不同键）。到点后 runLull → decideLull。 */
  protected def armLull(event: ChatMessage, chat: ChatInfo, c: LLMChatConfig): Task[Unit] =
    if (c.lullMs <= 0) ZIO.unit
    else
      debouncer.schedule(s"lull:${chat.serialize}", c.lullMs) {
        runLull(event).catchAll { err =>
          ZIO.succeed(logDebug(s"静音补话失败：${err.getMessage}"))
        }
      }

  /** 忙检查在外；判决进模块；开口则用裁判前快照 tryBeginLull。 */
  protected def runLull(event: ChatMessage): Task[Unit] = {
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
}
