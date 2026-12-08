package o.lartifa.jam.llm.gate

/** 开口冷却与每分钟上限（仅一份）。 */
final case class GateSettings(
  cooldownMs: Long = 8000L,
  maxRepliesPerMin: Int = 4,
)

object GateSettings {
  val Default: GateSettings = GateSettings()
}
