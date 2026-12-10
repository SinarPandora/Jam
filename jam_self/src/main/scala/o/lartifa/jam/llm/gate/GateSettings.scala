package o.lartifa.jam.llm.gate

/** 开口冷却、每分钟上限、换题短静默与叫名闭嘴静音（仅一份）。 */
final case class GateSettings(
  cooldownMs: Long = 8000L,
  maxRepliesPerMin: Int = 4,
  topicShiftQuietMessages: Int = 3,
  topicShiftQuietMs: Long = 45_000L,
  /** 叫名闭嘴后 LLM 闲聊静音时长；0 = 关闭 */
  nameShutMuteMs: Long = NameShutMuteLogic.DefaultMuteMs,
  /** 收紧闭嘴词；同条 Direct 命中才触发 */
  nameShutMutePhrases: List[String] = NameShutMuteLogic.DefaultPhrases,
  /** 触发后固定短回应 */
  nameShutMuteAck: String = NameShutMuteLogic.DefaultAck,
)

object GateSettings {
  val Default: GateSettings = GateSettings()
}
