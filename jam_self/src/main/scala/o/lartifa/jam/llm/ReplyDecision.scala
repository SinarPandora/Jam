package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyBudgetEnforcer.ApprovedLine
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.onebot.domain.ChatMessage

/**
 * 「说不说」判决结果（候选 B）。
 * 刀 2：ChatFallbackService 消费本结果再占坑/发送；拼 prompt 仍在外层。
 */
sealed trait ReplyDecision

object ReplyDecision {

  /** 本轮不回（门禁 / 裁判 / 预算全空 / 跟读硬过滤静默等）。 */
  final case class Skip(reason: String) extends ReplyDecision

  /** 群复读跟读：外层原样发出 text，不再走闲聊生成。 */
  final case class EchoFollow(text: String) extends ReplyDecision

  /** 叫名闭嘴触发：外层发固定短回应并已 arm 静音窗，不再走闲聊生成。 */
  final case class ShutMuteAck(text: String) extends ReplyDecision

  /** 群忙碌短回：外层发固定「我在忙呢」类文案；不开/不续叫醒窗。 */
  final case class BusyAck(text: String) extends ReplyDecision

  /**
   * 单线开口（立刻回或普通单线裁判后）。
   * @param action Short 或 Deep（Skip 已在策略里改写或滤掉）
   * @param deepThink 是否认真思考（已按冷却降级）
   * @param turnText 本轮展开后的用户文本
   * @param immediateTrigger 是否来自立刻回路径
   */
  final case class Single(
    action: Verdict,
    deepThink: Boolean,
    turnText: String,
    immediateTrigger: Boolean,
  ) extends ReplyDecision

  /**
   * 多线插话预算裁剪后的开口列表。
   * 空列表请用 [[Skip]]，不要构造空 Multi。
   * @param anchorEvent 生成/发送时用的锚点消息（窗口末条或触发条）
   */
  final case class Multi(
    approved: List[ApprovedLine],
    turnText: String,
    deepThink: Boolean,
    anchorEvent: ChatMessage,
  ) extends ReplyDecision

  /**
   * 插话路径附带的窗口水位：有 messageId 时外层 `markHandledUpTo`。
   * 门禁 Skip 等应留窗口时为 None。
   */
  final case class InterjectionResult(
    decision: ReplyDecision,
    markHandledUpToMsgId: Option[Long],
  )

  /**
   * 冷场判决结果。
   * @param markLullSpoken 是否占掉本轮冷场名额（与现网一致：作废/门禁 Skip/裁判后都为 true；「已用过」为 false）
   * @param lullSnapshot 仅开口时有值：裁判前拍的 (gen, humanSeq)，供外层 tryBeginLull
   */
  final case class LullResult(
    decision: ReplyDecision,
    markLullSpoken: Boolean,
    lullSnapshot: Option[(Long, Long)] = None,
  )

  /**
   * 立刻回路径：裁判结果是否开口、以及有效动作。
   * - NameOnly + Skip → 不开口
   * - 其它立刻触发 + Skip → 改成 Short（仍应一声）
   * - Short / Deep 原样保留
   */
  def effectiveImmediateVerdict(
    kind: ChatFallbackService.ImmediateKind,
    verdict: Verdict,
  ): Option[Verdict] =
    if (kind == ChatFallbackService.ImmediateKind.NameOnly && verdict == Verdict.Skip) None
    else if (verdict == Verdict.Skip) Some(Verdict.Short)
    else Some(verdict)

  /** 立刻回路径裁判不附记忆软信号。 */
  def attachMemoryHintOnImmediate: Boolean = false

  /** 普通单线 / 冷场 / 插话多线附记忆软信号。 */
  def attachMemoryHintOnNormal: Boolean = true

  def attachMemoryHintOnLull: Boolean = true

  def attachMemoryHintOnInterjection: Boolean = true
}
