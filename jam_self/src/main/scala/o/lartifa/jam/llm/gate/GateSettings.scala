package o.lartifa.jam.llm.gate

/** 开口冷却、每分钟上限、换题短静默、叫名闭嘴与叫醒活跃窗（仅一份）。 */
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
  /** 群忙碌时 Direct 叫醒活跃窗时长；0 = 关闭叫醒 */
  wakeActiveWindowMs: Long = WakeActiveWindowLogic.DefaultWakeMs,
  /** 忙碌短回固定文案 */
  busyAckText: String = BusyAckLogic.DefaultAck,
  /** 「怎么不说话」类触发词 */
  busyAckPhrases: List[String] = BusyAckLogic.DefaultPhrases,
)

object GateSettings {
  val Default: GateSettings = GateSettings()
}
