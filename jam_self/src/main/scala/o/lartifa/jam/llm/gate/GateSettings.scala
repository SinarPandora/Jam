package o.lartifa.jam.llm.gate

/** 开口冷却、每分钟上限与换题短静默（仅一份）。 */
final case class GateSettings(
  cooldownMs: Long = 8000L,
  maxRepliesPerMin: Int = 4,
  topicShiftQuietMessages: Int = 3,
  topicShiftQuietMs: Long = 45_000L,
)

object GateSettings {
  val Default: GateSettings = GateSettings()
}
