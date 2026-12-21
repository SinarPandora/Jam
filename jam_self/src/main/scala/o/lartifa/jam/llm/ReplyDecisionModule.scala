package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{
  BusyHoursRuntime,
  Engage,
  GateDecision,
  NameShutMute,
  NameShutMuteLogic,
  ReplyGate,
  Skip as GateSkip,
  TopicShiftSilence,
}
import o.lartifa.jam.llm.memory.MemoryEngine
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage}
import zio.{Task, ZIO}

/**
 * 「说不说」判决模块：开口顺序收口处。
 * 对外只回答 [[ReplyDecision]]；占坑、拼 prompt、发送留在 ChatFallbackService。
 *
 * 调度缝（不进本模块）：SenderBurst / InterjectionWindow 定时、思考后重跑、冷场闹钟、忙检查。
 * 外层到点后只调 decide*，再按结果发送。
 */
final class ReplyDecisionModule(
  protected val replyGate: () => ReplyGate,
  protected val replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
  protected val echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict],
  protected val replyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]],
  protected val memoryEngine: () => MemoryEngine,
  protected val recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]],
  protected val thinkEnabled: () => Boolean,
  protected val client: OpenAiChatClient,
  protected val cfg: () => LLMChatConfig,
  buildCandidateLines: (
    ChatMessage,
    Seq[MessageRecord],
    Vector[InterjectionWindow.PendingEntry],
    LLMChatConfig,
  ) => Task[List[TopicLineGrouper.CandidateLine]],
  asideHint: (ChatMessage, ChatInfo, LLMChatConfig) => Task[String],
  protected val usesDefaultReplyJudge: Boolean,
  protected val usesDefaultReplyLinesJudge: Boolean,
  protected val topicShiftSilence: TopicShiftSilence = TopicShiftSilence.shared,
  protected val nameShutMute: NameShutMute = NameShutMute.shared,
  protected val busyHours: BusyHoursRuntime = BusyHoursRuntime.shared,
  protected val effectiveFrequency: Int => Int = c => LLMReplyFrequency.effective(c),
  protected val nextPercent: () => Int = () => java.util.concurrent.ThreadLocalRandom.current().nextInt(100),
  nowMs: () => Long = () => System.currentTimeMillis(),
) extends ReplyDecisionSupport {

  /**
   * 立刻回：群忙碌门禁（忙短回 / Direct 叫醒）→ Direct∧闭嘴词 → 静音破窗 →
   * 裁判 → Skip 改写 → 破换题静默 → 是否认真思考。
   */
  def decideImmediate(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    kind: ChatFallbackService.ImmediateKind,
  ): Task[ReplyDecision] = {
    val chatKey = chat.serialize
    val now = nowMs()
    val gate = c.replyGate
    applyBusyHoursImmediate(event, chat, c, turnText, kind, now).flatMap {
      case Some(blocked) => ZIO.succeed(blocked)
      case None =>
        if (
          kind == ChatFallbackService.ImmediateKind.Direct &&
          NameShutMuteLogic.isEnabled(gate) &&
          NameShutMuteLogic.matchesShutPhrase(turnText, gate)
        ) {
          nameShutMute
            .arm(chatKey, now)
            .as(ReplyDecision.ShutMuteAck(NameShutMuteLogic.ackText(gate)))
        } else {
          checkNameShutMute(
            chat,
            c,
            now,
            scene = "立刻回",
            logSkip = kind != ChatFallbackService.ImmediateKind.Direct,
          ).flatMap {
            case GateSkip(reason) if kind != ChatFallbackService.ImmediateKind.Direct =>
              ZIO.succeed(ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"))
            case GateSkip(reason) =>
              // Direct 破叫名闭嘴窗后走正常立刻回
              nameShutMute.breakSilence(chatKey) *>
                ZIO.logInfo(s"点名解除闭嘴静音：群=$chatKey，原因=$reason") *>
                runImmediateJudged(event, chat, c, turnText, excludeIds, kind)
            case Engage =>
              runImmediateJudged(event, chat, c, turnText, excludeIds, kind)
          }
        }
    }
  }

  private def runImmediateJudged(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    kind: ChatFallbackService.ImmediateKind,
  ): Task[ReplyDecision] = {
    val chatKey = chat.serialize
    asideHint(event, chat, c).flatMap { hint =>
      judged(
        event,
        chat,
        lull = false,
        turnText,
        excludeIds,
        hint,
        attachMemoryHint = ReplyDecision.attachMemoryHintOnImmediate,
      ).flatMap { verdict =>
        ReplyDecision.effectiveImmediateVerdict(kind, verdict) match {
          case None =>
            ZIO.succeed(ReplyDecision.Skip("仅提名字，裁判判定不回"))
          case Some(effective) =>
            val deep = useDeepThink(effective, chatKey, immediate = true, c)
            topicShiftSilence.breakSilenceGet(chatKey).flatMap {
              case Some(w) =>
                val topic = Option(w.topicTitle).map(_.trim).filter(_.nonEmpty).getOrElse("新话题")
                ZIO.logInfo(
                  s"点名解除换题静默：群=$chatKey，话题=$topic，已旁听=${w.seenHumanMessages}条，方式=${immediateKindLabel(kind)}",
                )
              case None => ZIO.unit
            }.as(
              ReplyDecision.Single(
                action = effective,
                deepThink = deep,
                turnText = turnText,
                immediateTrigger = true,
              ),
            )
        }
      }
    }
  }

  /**
   * 普通单线：叫名闭嘴静音 → 换题硬静默 → 频率抽签 → 跟读互斥 → 门禁 → 裁判（带记忆 soft hint）。
   * 调用方须已处理思考暂缓与忙状态。
   */
  def decideNormal(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    excludeIds: Set[Long],
    skipGate: Boolean,
  ): Task[ReplyDecision] = {
    val now = nowMs()
    applyBusyHoursPassive(event, chat, c, now, scene = "普通").flatMap {
      case Some(blocked) => ZIO.succeed(blocked)
      case None =>
    checkNameShutMute(chat, c, now, scene = "普通").flatMap {
      case GateSkip(reason) =>
        ZIO.succeed(ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"))
      case Engage =>
        checkTopicSilence(event, chat, c, now, scene = "普通").flatMap {
          case GateSkip(reason) =>
            ZIO.succeed(ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"))
          case Engage =>
            checkFrequency(c) match {
              case Some(freqSkip) => ZIO.succeed(freqSkip)
              case None =>
                decideEchoOrContinue(event, chat, c, excludeIds, skipGate).flatMap {
                  case Some(echoDecision) => ZIO.succeed(echoDecision)
                  case None =>
                    (if (skipGate) ZIO.succeed(Engage)
                     else replyGate().decide(event, chat, now)).flatMap {
                      case GateSkip(reason) =>
                        ZIO.succeed(ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"))
                      case Engage =>
                        asideHint(event, chat, c).flatMap { hint =>
                          judged(
                            event,
                            chat,
                            lull = false,
                            turnText,
                            excludeIds,
                            hint,
                            attachMemoryHint = ReplyDecision.attachMemoryHintOnNormal,
                          ).map {
                            case Verdict.Skip =>
                              ReplyDecision.Skip("接话裁判：不回")
                            case verdict =>
                              val deep = useDeepThink(verdict, chat.serialize, immediate = false, c)
                              ReplyDecision.Single(
                                action = verdict,
                                deepThink = deep,
                                turnText = turnText,
                                immediateTrigger = false,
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

  /**
   * 群多线插空：忙碌门禁 → 叫名闭嘴静音 → 换题硬静默 → 频率抽签 → 跟读 → 门禁 → 整理线 → 裁判 → 预算。
   * 调用方须已处理思考暂缓与忙状态；窗口水位见 [[ReplyDecision.InterjectionResult]]。
   */
  def decideInterjection(
    triggerEvent: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    pending: Vector[InterjectionWindow.PendingEntry],
    skipGate: Boolean,
  ): Task[ReplyDecision.InterjectionResult] = {
    val excludeIds = Set(triggerEvent.messageId)
    val now = nowMs()
    applyBusyHoursPassive(triggerEvent, chat, c, now, scene = "插话").flatMap {
      case Some(blocked) =>
        ZIO.succeed(
          ReplyDecision.InterjectionResult(decision = blocked, markHandledUpToMsgId = None),
        )
      case None =>
    checkNameShutMute(chat, c, now, scene = "插话").flatMap {
      case GateSkip(reason) =>
        ZIO.succeed(
          ReplyDecision.InterjectionResult(
            decision = ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"),
            markHandledUpToMsgId = None,
          ),
        )
      case Engage =>
        checkTopicSilence(triggerEvent, chat, c, now, scene = "插话").flatMap {
      case GateSkip(reason) =>
        ZIO.succeed(
          ReplyDecision.InterjectionResult(
            decision = ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"),
            markHandledUpToMsgId = None,
          ),
        )
      case Engage =>
        checkFrequency(c) match {
          case Some(freqSkip) =>
            val maxId =
              (pending.map(_.messageId) :+ triggerEvent.messageId).filter(_ > 0L).maxOption
            ZIO.succeed(
              ReplyDecision.InterjectionResult(
                decision = freqSkip,
                markHandledUpToMsgId = maxId,
              ),
            )
          case None =>
            decideEchoOrContinue(triggerEvent, chat, c, excludeIds, skipGate).flatMap {
              case Some(echoDecision) =>
                ZIO.succeed(
                  ReplyDecision.InterjectionResult(
                    decision = echoDecision,
                    markHandledUpToMsgId = Some(triggerEvent.messageId).filter(_ > 0L),
                  ),
                )
              case None =>
                (if (skipGate) ZIO.succeed(Engage)
                 else replyGate().decide(triggerEvent, chat, now)).flatMap {
                  case GateSkip(reason) =>
                    ZIO.succeed(
                      ReplyDecision.InterjectionResult(
                        decision = ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason"),
                        markHandledUpToMsgId = None,
                      ),
                    )
                  case Engage =>
                    val engine = memoryEngine()
                    val fetchLimit = math.min(200, engine.dialogueContextSize * 3 + 8)
                    for {
                      history <- recentHistory(triggerEvent, fetchLimit).orLogDefault("插话判决读取近期消息失败", Seq.empty)
                      candidates <- buildCandidateLines(triggerEvent, history, pending, c)
                      result <-
                        if (candidates.isEmpty) {
                          val maxId =
                            (pending.map(_.messageId) :+ triggerEvent.messageId).filter(_ > 0L).maxOption
                          ZIO.succeed(
                            ReplyDecision.InterjectionResult(
                              decision = ReplyDecision.Skip("无有效候选线，跳过裁判"),
                              markHandledUpToMsgId = maxId,
                            ),
                          )
                        } else {
                  val anchorEvent = pending.lastOption.map(_.event).getOrElse(triggerEvent)
                  val latestTurnText = candidates.last.summaryLine
                  val legacyTurnText = pending.lastOption
                    .map(_.expandedText)
                    .filter(_.nonEmpty)
                    .getOrElse(Option(anchorEvent.message).getOrElse(latestTurnText))
                  for {
                    hint <- asideHint(anchorEvent, chat, c)
                    silence <- buildSilenceWithMemory(anchorEvent, chat, latestTurnText, hint)
                    judgments <- judgeCandidateLines(
                      anchorEvent,
                      candidates,
                      silence,
                      excludeIds,
                      history,
                      legacyTurnText,
                    )
                    maxId =
                      (pending.map(_.messageId) :+ triggerEvent.messageId).filter(_ > 0L).maxOption
                    approved = ReplyBudgetEnforcer.enforce(
                      candidates,
                      judgments,
                      maxDeep = c.maxDeepLines,
                      maxLight = c.maxLightLines,
                    )
                  } yield {
                    val decision =
                      if (approved.isEmpty) ReplyDecision.Skip("接话裁判：全部线不回")
                      else {
                        val wantsThink = approved.exists(_.action == LineAction.Deep(think = true))
                        val deep =
                          if (wantsThink)
                            useDeepThink(Verdict.Deep, chat.serialize, immediate = false, c)
                          else false
                        val effectiveApproved =
                          if (deep) approved
                          else
                            approved.map {
                              case ApprovedLine(l, LineAction.Deep(true)) =>
                                ApprovedLine(l, LineAction.Deep(false))
                              case other => other
                            }
                        ReplyDecision.Multi(
                          approved = effectiveApproved,
                          // 开口和选图用展开后的原文；90 字摘要只留给上面的裁判
                          turnText = legacyTurnText,
                          deepThink = deep,
                          anchorEvent = anchorEvent,
                        )
                      }
                    ReplyDecision.InterjectionResult(
                      decision = decision,
                      markHandledUpToMsgId = maxId,
                    )
                  }
                }
            } yield result
                }
            }
        }
    }
    }
    }
  }

  /**
   * 冷场补话判决（闹钟与忙检查在外层）。
   * @param turnText 已展开的触发句
   * @param history 近期历史（用于「最近一条是否自己」）
   * @param captureSnapshot 门禁放行后、裁判前调用，保存 (gen, humanSeq)
   */
  def decideLull(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    history: Seq[MessageRecord],
    captureSnapshot: Task[(Long, Long)],
  ): Task[ReplyDecision.LullResult] =
    replyGate().lullAlreadySpoken(chat).flatMap {
      case true =>
        ZIO.succeed(
          ReplyDecision.LullResult(
            decision = ReplyDecision.Skip("静音补话已用过"),
            markLullSpoken = false,
          ),
        )
      case false =>
        if (ChatFallbackService.latestIsBotSelf(history, event.selfId))
          ZIO.succeed(
            ReplyDecision.LullResult(
              decision = ReplyDecision.Skip("静音到期时最近一条是自己，机会作废"),
              markLullSpoken = true,
            ),
          )
        else {
          val now = nowMs()
          applyBusyHoursPassive(event, chat, c, now, scene = "冷场").flatMap {
            case Some(blocked) =>
              ZIO.succeed(
                ReplyDecision.LullResult(decision = blocked, markLullSpoken = true),
              )
            case None =>
              checkNameShutMute(chat, c, now, scene = "冷场").flatMap {
                case GateSkip(reason) =>
                  ZIO.succeed(
                    ReplyDecision.LullResult(
                      decision = ReplyDecision.Skip(s"静音补话门禁跳过：$reason"),
                      markLullSpoken = true,
                    ),
                  )
                case Engage =>
                  checkTopicSilence(event, chat, c, now, scene = "冷场").flatMap {
                    case GateSkip(reason) =>
                      ZIO.succeed(
                        ReplyDecision.LullResult(
                          decision = ReplyDecision.Skip(s"静音补话门禁跳过：$reason"),
                          markLullSpoken = true,
                        ),
                      )
                    case Engage =>
                      checkFrequency(c) match {
                        case Some(freqSkip) =>
                          ZIO.succeed(
                            ReplyDecision.LullResult(
                              decision = freqSkip,
                              markLullSpoken = true,
                            ),
                          )
                        case None =>
                          replyGate().decide(event, chat, now).flatMap {
                            case GateSkip(reason) =>
                              ZIO.succeed(
                                ReplyDecision.LullResult(
                                  decision = ReplyDecision.Skip(s"静音补话门禁跳过：$reason"),
                                  markLullSpoken = true,
                                ),
                              )
                            case Engage =>
                              for {
                                snap <- captureSnapshot
                                verdict <- judged(
                                  event,
                                  chat,
                                  lull = true,
                                  turnText,
                                  Set(event.messageId),
                                  extraHint = "",
                                  attachMemoryHint = ReplyDecision.attachMemoryHintOnLull,
                                )
                              } yield verdict match {
                                case Verdict.Skip =>
                                  ReplyDecision.LullResult(
                                    decision = ReplyDecision.Skip("静音裁判：不回"),
                                    markLullSpoken = true,
                                  )
                                case action =>
                                  val deep =
                                    useDeepThink(action, chat.serialize, immediate = false, c)
                                  ReplyDecision.LullResult(
                                    decision = ReplyDecision.Single(
                                      action = action,
                                      deepThink = deep,
                                      turnText = turnText,
                                      immediateTrigger = false,
                                    ),
                                    markLullSpoken = true,
                                    lullSnapshot = Some(snap),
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
