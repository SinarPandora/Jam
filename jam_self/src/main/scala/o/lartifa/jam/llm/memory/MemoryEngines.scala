package o.lartifa.jam.llm.memory

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.neuron.NeuronMemoryEngine
import o.lartifa.jam.pool.JamContext

/**
 * 按 `llm_chat.memory.engine` 解析当前引擎（mai_bot | neuron 互斥）。
 */
object MemoryEngines {

  val MaiBot: String = "mai_bot"
  val Neuron: String = "neuron"

  def normalize(name: String): String = {
    val n = Option(name).map(_.trim.toLowerCase).getOrElse("")
    n match {
      case Neuron => Neuron
      case MaiBot | "" | "maibot" | "default" => MaiBot
      case other => other
    }
  }

  def current(cfg: () => LlmChatConfig = () => LlmChatConfig.config): MemoryEngine =
    normalize(cfg().memoryEngine) match {
      case Neuron =>
        if (cfg().embeddingModel.isBlank) {
          val logger = JamContext.loggerFactory.get().getLogger(MemoryEngines.getClass)
          logger.warning("memory.engine=neuron 但 embedding_model 为空：工作记忆可能一直为空")
        }
        NeuronMemoryEngine.shared
      case _ =>
        MaiBotMemoryEngine.shared
    }
}
