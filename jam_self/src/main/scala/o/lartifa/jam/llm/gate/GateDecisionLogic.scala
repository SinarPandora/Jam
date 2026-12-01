package o.lartifa.jam.llm.gate

/**
 * 非立即门禁纯逻辑（单测用）。
 */
object GateDecisionLogic {

  final case class SlotView(
    lastSpokeMs: Long,
    spokeTimesMs: List[Long],
    humanSinceSpoke: Int,
  )

  def decide(
    settings: GateSettings,
    slot: SlotView,
    nowMs: Long,
  ): GateDecision = {
    val windowStart = nowMs - 60_000L
    val recent = slot.spokeTimesMs.count(_ >= windowStart)
    if (recent >= settings.maxRepliesPerMin)
      return Skip(s"速率上限 ${settings.maxRepliesPerMin}/min")

    val inCooldown =
      slot.lastSpokeMs > 0L && (nowMs - slot.lastSpokeMs) < settings.cooldownMs
    if (inCooldown) Skip(s"冷却中 ${settings.cooldownMs}ms")
    else Engage
  }
}
