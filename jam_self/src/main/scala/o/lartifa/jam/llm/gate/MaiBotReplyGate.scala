package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LlmChatConfig

final class MaiBotReplyGate(
  state: SessionGateState = SessionGateState.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends SharedReplyGate(state, () => cfg().maiBotGate)

object MaiBotReplyGate {
  val shared: MaiBotReplyGate = new MaiBotReplyGate()
}
