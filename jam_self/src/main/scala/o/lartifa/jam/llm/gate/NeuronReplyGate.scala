package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LlmChatConfig

/** neuron 引擎的硬门禁参数；是否接话另走 ReplyJudge。 */
final class NeuronReplyGate(
  state: SessionGateState = SessionGateState.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends SharedReplyGate(state, () => cfg().neuronGate)

object NeuronReplyGate {
  val shared: NeuronReplyGate = new NeuronReplyGate()
}
