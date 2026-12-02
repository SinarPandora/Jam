package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.MemoryEngines

object ReplyGates {

  def current(cfg: () => LlmChatConfig = () => LlmChatConfig.config): ReplyGate =
    MemoryEngines.normalize(cfg().memoryEngine) match {
      case MemoryEngines.Neuron    => NeuronReplyGate.shared
      case MemoryEngines.TopicCard => TopicCardReplyGate.shared
      case _                       => MaiBotReplyGate.shared
    }
}
