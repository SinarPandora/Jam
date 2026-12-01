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
    weakHit: Boolean,
    neuronHit: Boolean,
  ): GateDecision = {
    val windowStart = nowMs - 60_000L
    val recent = slot.spokeTimesMs.count(_ >= windowStart)
    if (recent >= settings.maxRepliesPerMin)
      return Skip(s"速率上限 ${settings.maxRepliesPerMin}/min")

    val silenceOk = slot.humanSinceSpoke >= settings.silenceHumanMsgs
    val inCooldown =
      slot.lastSpokeMs > 0L && (nowMs - slot.lastSpokeMs) < settings.cooldownMs
    if (inCooldown && !silenceOk)
      return Skip(s"冷却中 ${settings.cooldownMs}ms")

    val relevant =
      (settings.useWeakRelevance && weakHit) ||
        (settings.useNeuronRelevance && neuronHit) ||
        silenceOk
    if (relevant) Engage
    else Skip("无相关性且未达沉默配额")
  }
}
