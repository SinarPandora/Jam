package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{
  ActivityCalendarLogic,
  BusyHoursGate,
  BusyHoursRuntime,
  Engage,
  GateDecision,
  NameShutMute,
  ReplyGate,
  Skip as GateSkip,
  TopicShiftSilence,
}
import o.lartifa.jam.llm.memory.MemoryEngine
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage}
import zio.{Task, ZIO}

/**
 * ReplyDecisionModule 私有助手：门禁 / 频率 / 跟读 / 静默拼装 / 多线裁判。
 * 单独成文件只为压行数；行为与搬家前相同。
 */
private[llm] trait ReplyDecisionSupport {
  protected def replyGate: () => ReplyGate
  protected def replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict]
  protected def echoFollowJudge: (ChatMessage, GroupEchoFollow.Hit, Set[Long]) => Task[GroupEchoFollow.Verdict]
  protected def replyLinesJudge: (
    ChatMessage,
    List[TopicLineGrouper.CandidateLine],
    String,
    Set[Long],
    Seq[MessageRecord],
  ) => Task[Map[String, LineAction]]
  protected def memoryEngine: () => MemoryEngine
  protected def recentHistory: (ChatMessage, Int) => Task[Seq[MessageRecord]]
  protected def thinkEnabled: () => Boolean
  protected def client: OpenAiChatClient
  protected def cfg: () => LLMChatConfig
  protected def usesDefaultReplyJudge: Boolean
  protected def usesDefaultReplyLinesJudge: Boolean
  protected def topicShiftSilence: TopicShiftSilence
  protected def nameShutMute: NameShutMute
  protected def busyHours: BusyHoursRuntime
  protected def effectiveFrequency: Int => Int
  protected def nextPercent: () => Int

  protected def immediateKindLabel(kind: ChatFallbackService.ImmediateKind): String =
    kind match {
      case ChatFallbackService.ImmediateKind.Direct   => "直接点名或引用"
      case ChatFallbackService.ImmediateKind.NameOnly => "仅提名字"
      case ChatFallbackService.ImmediateKind.None     => "普通"
    }

  private def isBusySlot(mode: ActivityCalendarLogic.CalendarMode, now: Long): Boolean =
    ActivityCalendarLogic.isCalendarConfigured(mode) &&
      ActivityCalendarLogic.periodAt(mode, now) == ActivityCalendarLogic.Period.Busy

  protected def checkNameShutMute(
    chat: ChatInfo,
    c: LLMChatConfig,
    now: Long,
    scene: String = "被动",
    logSkip: Boolean = true,
  ): Task[GateDecision] =
    nameShutMute.check(chat.serialize, c.replyGate, now).flatMap {
      case d @ GateSkip(reason) if logSkip =>
        ZIO.logInfo(s"闭嘴静音拦截（$scene）：群=${chat.serialize}，原因=$reason").as(d)
      case d =>
        ZIO.succeed(d)
    }

  /**
   * 群忙碌立刻回门禁：忙短回 / Skip / Pass（Direct 时可能已 arm 叫醒窗）。
   * 私聊与未设日历直接 Pass。夜间睡眠由 GoASleep 换监听器，不进本路径。
   */
  protected def applyBusyHoursImmediate(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    turnText: String,
    kind: ChatFallbackService.ImmediateKind,
    now: Long,
  ): Task[Option[ReplyDecision]] = {
    val gate = c.replyGate
    val chatKey = chat.serialize
    busyHours.loadMode(chat, now).flatMap { mode =>
      busyHours.isAwake(chatKey, gate, now).flatMap { awake =>
        val arm =
          BusyHoursGate.shouldArmWake(event, kind, turnText, mode, gate, now)
        val armFx =
          if (arm)
            busyHours.armWake(chatKey, now) *>
              ZIO.logInfo(
                s"忙碌时段叫醒窗${if (awake) "续期" else "开启"}：群=$chatKey，方式=${immediateKindLabel(kind)}，窗口=${gate.wakeActiveWindowMs / 1000L}s",
              )
          else ZIO.unit
        armFx *> {
          BusyHoursGate.decideImmediate(event, kind, turnText, mode, awake || arm, gate, now) match {
            case BusyHoursGate.ImmediateOutcome.Pass =>
              if (!arm && event.isInstanceOf[GroupMessage] && isBusySlot(mode, now) && awake)
                ZIO
                  .logInfo(s"忙碌时段命中叫醒窗（立刻回）：群=$chatKey，方式=${immediateKindLabel(kind)}")
                  .as(None)
              else ZIO.succeed(None)
            case BusyHoursGate.ImmediateOutcome.Ack(text) =>
              ZIO
                .logInfo(s"忙碌时段触发忙短回：群=$chatKey，回复=${text.take(20)}")
                .as(Some(ReplyDecision.BusyAck(text)))
            case BusyHoursGate.ImmediateOutcome.Skip(reason) =>
              ZIO
                .logInfo(s"忙碌时段拦截（立刻回）：群=$chatKey，原因=$reason")
                .as(Some(BusyHoursGate.toReplySkip(reason)))
          }
        }
      }
    }
  }

  /** 普通 / 插话 / 冷场：忙碌且无叫醒窗则 Skip。 */
  protected def applyBusyHoursPassive(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    now: Long,
    scene: String = "被动",
  ): Task[Option[ReplyDecision]] = {
    val chatKey = chat.serialize
    busyHours.loadMode(chat, now).flatMap { mode =>
      busyHours.isAwake(chatKey, c.replyGate, now).flatMap { awake =>
        BusyHoursGate.decidePassive(event, mode, awake, now) match {
          case BusyHoursGate.PassiveOutcome.Pass =>
            if (event.isInstanceOf[GroupMessage] && isBusySlot(mode, now) && awake)
              ZIO.logInfo(s"忙碌时段命中叫醒窗（$scene）：群=$chatKey").as(None)
            else ZIO.succeed(None)
          case BusyHoursGate.PassiveOutcome.Skip(reason) =>
            ZIO
              .logInfo(s"忙碌时段拦截（$scene）：群=$chatKey，原因=$reason")
              .as(Some(BusyHoursGate.toReplySkip(reason)))
        }
      }
    }
  }

  protected def checkTopicSilence(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    now: Long,
    scene: String = "被动",
  ): Task[GateDecision] =
    if (!event.isInstanceOf[GroupMessage]) ZIO.succeed(Engage)
    else
      topicShiftSilence.check(chat.serialize, c.replyGate, now).flatMap {
        case d @ GateSkip(reason) =>
          ZIO.logInfo(s"换题静默拦截（$scene）：群=${chat.serialize}，原因=$reason").as(d)
        case d =>
          ZIO.succeed(d)
      }

  protected def checkFrequency(c: LLMChatConfig): Option[ReplyDecision.Skip] = {
    val freq = LLMReplyFrequency.clamp(effectiveFrequency(c.replyFrequency))
    if (freq >= 100) None
    else if (freq <= 0) Some(ReplyDecision.Skip("LLM 回复频率跳过（0%）"))
    else if (nextPercent() >= freq) Some(ReplyDecision.Skip(s"LLM 回复频率跳过（${freq}%）"))
    else None
  }

  /**
   * @return None 表示不是跟读支路，继续闲聊判决；Some 表示本轮已由跟读吃掉（含静默）。
   */
  protected def decideEchoOrContinue(
    event: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    excludeIds: Set[Long],
    skipGate: Boolean,
  ): Task[Option[ReplyDecision]] = {
    if (!c.echoFollowEnabled || !event.isInstanceOf[GroupMessage]) ZIO.succeed(None)
    else {
      val raw = Option(event.message).getOrElse("")
      recentHistory(event, math.max(8, c.echoFollowMinHumans + 4)).flatMap { hist =>
        GroupEchoFollow.classify(event, hist, raw, c) match {
          case None =>
            ZIO.succeed(None)
          case Some(Left(())) =>
            ZIO.succeed(Some(ReplyDecision.Skip("群复读硬过滤未过，静默")))
          case Some(Right(hit)) =>
            (if (skipGate) ZIO.succeed(Engage)
             else replyGate().decide(event, chat, System.currentTimeMillis())).flatMap {
              case GateSkip(reason) =>
                ZIO.succeed(Some(ReplyDecision.Skip(s"群复读门禁跳过：$reason")))
              case Engage =>
                echoFollowJudge(event, hit, excludeIds).map {
                  case GroupEchoFollow.Verdict.Skip =>
                    Some(ReplyDecision.Skip("群复读判定：不跟"))
                  case GroupEchoFollow.Verdict.Follow =>
                    Some(ReplyDecision.EchoFollow(hit.text))
                }
            }
        }
      }
    }
  }

  protected def buildSilenceWithMemory(
    event: ChatMessage,
    chat: ChatInfo,
    turnText: String,
    extraHint: String,
  ): Task[String] =
    composeSilence(event, chat, turnText, extraHint, attachMemoryHint = true, "静默提示读取记忆失败")

  protected def judgeCandidateLines(
    event: ChatMessage,
    candidates: List[TopicLineGrouper.CandidateLine],
    silenceHint: String,
    excludeIds: Set[Long],
    history: Seq[MessageRecord],
    latestTurnText: String,
  ): Task[Map[String, LineAction]] =
    if (usesDefaultReplyLinesJudge && !usesDefaultReplyJudge) {
      replyJudge(event, false, silenceHint, latestTurnText, excludeIds).map {
        case Verdict.Skip  => Map(candidates.last.id -> LineAction.Skip)
        case Verdict.Short => Map(candidates.last.id -> LineAction.Deep(think = false))
        case Verdict.Deep  => Map(candidates.last.id -> LineAction.Deep(think = true))
      }
    } else if (usesDefaultReplyLinesJudge) {
      ReplyJudge.decideLines(
        event = event,
        candidates = candidates,
        silenceHint = silenceHint,
        excludeMessageIds = excludeIds,
        historyOverride = Some(history),
        client = client,
        cfg = cfg,
      )
    } else {
      replyLinesJudge(event, candidates, silenceHint, excludeIds, history)
    }

  protected def judged(
    event: ChatMessage,
    chat: ChatInfo,
    lull: Boolean,
    turnText: String,
    excludeIds: Set[Long],
    extraHint: String,
    attachMemoryHint: Boolean,
  ): Task[Verdict] =
    composeSilence(event, chat, turnText, extraHint, attachMemoryHint, "回复判决读取记忆提示失败")
      .flatMap(silence => replyJudge(event, lull, silence, turnText, excludeIds))

  protected def composeSilence(
    event: ChatMessage,
    chat: ChatInfo,
    turnText: String,
    extraHint: String,
    attachMemoryHint: Boolean,
    memoryFailScene: String,
  ): Task[String] =
    replyGate().humanSilence(chat).flatMap { case (n, ever) =>
      val base =
        Seq(ReplyJudge.silenceLine(n, ever), extraHint).map(_.trim).filter(_.nonEmpty).mkString("\n")
      val hint =
        if (!attachMemoryHint) ZIO.succeed("")
        else
          memoryEngine()
            .buildJudgeHint(chat, event, recentLines = Nil, currentText = turnText)
            .orLogDefault(memoryFailScene, "")
      hint.map(m => Seq(base, m).map(_.trim).filter(_.nonEmpty).mkString("\n"))
    }

  protected def useDeepThink(
    verdict: Verdict,
    chatKey: String,
    immediate: Boolean,
    c: LLMChatConfig,
  ): Boolean =
    if (verdict != Verdict.Deep || !thinkEnabled()) false
    else if (!immediate && ReplyThinkStats.inCooldown(chatKey, c.thinkCooldownMs)) false
    else true
}
