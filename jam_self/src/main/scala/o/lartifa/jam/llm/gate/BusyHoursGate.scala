package o.lartifa.jam.llm.gate

import o.lartifa.jam.common.config.BusyPeriodSettings
import o.lartifa.jam.llm.ChatFallbackService.ImmediateKind
import o.lartifa.jam.llm.ReplyDecision
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage}
import zio.{Task, UIO}

/**
 * 群聊忙碌门禁决策（挂在 ReplyDecisionModule 入口）：
 * 私聊跳过；未设忙碌 / 活跃时段 / 叫醒窗内 → 放行；
 * 忙碌且无窗：忙短回 / Direct 叫醒 / 其余 Skip。
 * 未设群日历时，忙碌看全局 `busy_periods` 当前格。
 *
 * 夜间 GoASleep 换整机监听器，本门禁只作用清醒时段群聊 LLM（SXDL 不经此）。
 */
object BusyHoursGate {

  sealed trait ImmediateOutcome
  object ImmediateOutcome {
    /** 不拦，继续现网立刻回（可能已 arm 叫醒窗）。 */
    case object Pass extends ImmediateOutcome
    final case class Ack(text: String) extends ImmediateOutcome
    final case class Skip(reason: String) extends ImmediateOutcome
  }

  sealed trait PassiveOutcome
  object PassiveOutcome {
    case object Pass extends PassiveOutcome
    final case class Skip(reason: String) extends PassiveOutcome
  }

  /**
   * @return true 表示当前应视为「可主动闲聊」（活跃或叫醒窗内）
   */
  def isChatActive(
    mode: ActivityCalendarLogic.CalendarMode,
    awake: Boolean,
    nowMs: Long,
  ): Boolean = {
    if (!ActivityCalendarLogic.isCalendarConfigured(mode)) true
    else
      ActivityCalendarLogic.periodAt(mode, nowMs) match {
        case ActivityCalendarLogic.Period.Active => true
        case ActivityCalendarLogic.Period.Busy   => awake
      }
  }

  def decideImmediate(
    event: ChatMessage,
    kind: ImmediateKind,
    turnText: String,
    mode: ActivityCalendarLogic.CalendarMode,
    awake: Boolean,
    settings: GateSettings,
    nowMs: Long,
  ): ImmediateOutcome = {
    if (!event.isInstanceOf[GroupMessage]) ImmediateOutcome.Pass
    else if (isChatActive(mode, awake, nowMs)) ImmediateOutcome.Pass
    else if (BusyAckLogic.shouldBusyAck(kind, turnText, settings))
      ImmediateOutcome.Ack(BusyAckLogic.ackText(settings))
    else if (kind == ImmediateKind.Direct) ImmediateOutcome.Pass // 调用方先 arm 再 Pass
    else ImmediateOutcome.Skip("群忙碌时段，未叫醒且非忙短回")
  }

  /** Direct 在忙碌期是否应武装/续命叫醒窗（忙短回除外）。 */
  def shouldArmWake(
    event: ChatMessage,
    kind: ImmediateKind,
    turnText: String,
    mode: ActivityCalendarLogic.CalendarMode,
    settings: GateSettings,
    nowMs: Long,
  ): Boolean = {
    if (!event.isInstanceOf[GroupMessage]) false
    else if (!WakeActiveWindowLogic.isEnabled(settings)) false
    else if (!ActivityCalendarLogic.isCalendarConfigured(mode)) false
    else if (ActivityCalendarLogic.periodAt(mode, nowMs) != ActivityCalendarLogic.Period.Busy)
      false
    else if (BusyAckLogic.shouldBusyAck(kind, turnText, settings)) false
    else kind == ImmediateKind.Direct
  }

  def decidePassive(
    event: ChatMessage,
    mode: ActivityCalendarLogic.CalendarMode,
    awake: Boolean,
    nowMs: Long,
  ): PassiveOutcome = {
    if (!event.isInstanceOf[GroupMessage]) PassiveOutcome.Pass
    else if (isChatActive(mode, awake, nowMs)) PassiveOutcome.Pass
    else PassiveOutcome.Skip("群忙碌时段，LLM 普通/插话/冷场跳过")
  }

  def toReplySkip(reason: String): ReplyDecision.Skip =
    ReplyDecision.Skip(s"LLM 闲聊门禁跳过：$reason")
}

/**
 * 门禁运行时：群日历优先；未设日历时看全局钟点段排程；再加叫醒窗。
 */
final class BusyHoursRuntime(
  calendar: ActivityCalendar,
  wake: WakeActiveWindow,
  schedule: () => BusyPeriodSettings = () => BusyPeriodSettings.Disabled,
) {

  def loadMode(chat: ChatInfo, nowMs: Long): Task[ActivityCalendarLogic.CalendarMode] =
    calendar.modeFor(chat, nowMs).map { mode =>
      if (ActivityCalendarLogic.isCalendarConfigured(mode)) mode
      else BusyPeriodLogic.modeAt(schedule(), nowMs)
    }

  def isAwake(chatKey: String, settings: GateSettings, nowMs: Long): UIO[Boolean] =
    wake.checkAwake(chatKey, settings, nowMs)

  def armWake(chatKey: String, nowMs: Long): UIO[Unit] =
    wake.arm(chatKey, nowMs)
}

object BusyHoursRuntime {
  def make(
    calendar: ActivityCalendar = ActivityCalendar.shared,
    wake: WakeActiveWindow = WakeActiveWindow.shared,
    schedule: () => BusyPeriodSettings = () => BusyPeriodSettings.Disabled,
  ): BusyHoursRuntime =
    new BusyHoursRuntime(calendar, wake, schedule)

  lazy val shared: BusyHoursRuntime =
    make(schedule = () => BusyPeriodSettings.live)
}
