package o.lartifa.jam.llm.gate

final case class GateSettings(
  cooldownMs: Long = 8000L,
  maxRepliesPerMin: Int = 4,
  silenceHumanMsgs: Int = 6,
  useWeakRelevance: Boolean = true,
  useNeuronRelevance: Boolean = false,
)

object GateSettings {
  val MaiBotDefault: GateSettings = GateSettings(silenceHumanMsgs = 6, useNeuronRelevance = false)
  val NeuronDefault: GateSettings = GateSettings(silenceHumanMsgs = 8, useNeuronRelevance = true)
  val TopicCardDefault: GateSettings = GateSettings(silenceHumanMsgs = 8, useNeuronRelevance = false)
}
