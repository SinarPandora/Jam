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
 * 立刻回路径、叫名闭嘴短回应、思考后重跑。
 */
private[llm] trait ChatFallbackImmediate { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

  protected def runImmediatePath(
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
        ZIO.logDebug(reason)
      case ReplyDecision.ShutMuteAck(text) =>
        sendShutMuteAck(event, chat, c, text)
      case ReplyDecision.BusyAck(text) =>
        sendBusyAck(event, chat, c, text)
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
        ZIO.logDebug(s"立刻回路径未预期判决：$other")
    }
  }

  /** 群忙碌：发固定短回应；不开叫醒窗（判决里也未 arm）。 */
  protected def sendBusyAck(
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
                  ZIO.logInfo(s"已有更新的回复，取消发送忙碌短回应：群=$chatKey")
                else
                  ZIO
                    .attempt(event.respond(text))
                    .flatMap { sentId =>
                      saveBotReply(event, text, sentId)
                        .catchAll { err =>
                          ZIO.logDebug(s"记下忙碌短回应失败：${err.getMessage}").as(false)
                        }
                        .unit
                    } *>
                    recordReplyPlaceholder(event, "忙碌短回应")
                      .catchAll { err =>
                        ZIO.logDebug(s"写入忙碌短回应占位失败：${err.getMessage}").as(false)
                      }
                      .unit *>
                    replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                    ZIO.logInfo(s"忙碌短回应已发出：群=$chatKey，回复=${text.take(20)}")
              }
            }
            .catchAllCause { cause =>
              ZIO.logWarning(s"忙碌短回应失败：${cause.prettyPrint.take(800)}")
            }
    }
  }

  /** 叫名闭嘴：发固定短回应；静音窗已在判决里 arm。 */
  protected def sendShutMuteAck(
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
                  ZIO.logInfo(s"已有更新的回复，取消发送闭嘴短回应：群=$chatKey")
                else
                  ZIO
                    .attempt(event.respond(text))
                    .flatMap { sentId =>
                      saveBotReply(event, text, sentId)
                        .catchAll { err =>
                          ZIO.logDebug(s"记下闭嘴短回应失败：${err.getMessage}").as(false)
                        }
                        .unit
                    } *>
                    recordReplyPlaceholder(event, "叫名闭嘴短回应")
                      .catchAll { err =>
                        ZIO.logDebug(s"写入闭嘴短回应占位失败：${err.getMessage}").as(false)
                      }
                      .unit *>
                    replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                    topicShiftSilence.breakSilence(chatKey) *>
                    ZIO.succeed(TopicStallTracker.shared.noteBotReply(chatKey, text)) *>
                    ZIO.logInfo(
                      s"闭嘴静音已开启并短回应：群=$chatKey，回复=${text.take(20)}，时长=${c.replyGate.nameShutMuteMs / 1000L}s",
                    )
              }
            }
            .catchAllCause { cause =>
              ZIO.logWarning(s"叫名闭嘴短回应失败：${cause.prettyPrint.take(800)}")
            }
    }
  }

  /** 调度：思考结束后再跑一遍「何时回复」（仍走 decide*，插话/普通可 skipGate）。 */
  protected def scheduleRerunAfterThink(pending: PendingAfterThink): Task[Unit] =
    debouncer.schedule(s"rerun:${pending.chatKey}", 0L) {
      rerunAfterThink(pending).catchAllCause { cause =>
        ZIO.logWarning(s"思考后重跑何时回复失败：${cause.prettyPrint.take(800)}")
      }
    }

  protected def rerunAfterThink(pending: PendingAfterThink): Task[Unit] = {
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
}
