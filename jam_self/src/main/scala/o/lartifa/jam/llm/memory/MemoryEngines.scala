package o.lartifa.jam.llm.memory

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.pool.JamContext

/**
 * 按 `llm_chat.memory.engine` 解析当前引擎。
 * PR-A 仅实现 mai_bot；neuron 在后续 PR 接入前若被选中，大声告警并暂用 mai_bot。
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

  def current(cfg: () => LlmChatConfig = () => LlmChatConfig.config): MemoryEngine = {
    normalize(cfg().memoryEngine) match {
      case Neuron =>
        // PR-B 落地前的安全回退；合入 NeuronMemoryEngine 后改此分支
        val logger = JamContext.loggerFactory.get().getLogger(MemoryEngines.getClass)
        logger.warning("memory.engine=neuron 尚未接入，暂用 mai_bot；请合并 neuron PR 后再切")
        MaiBotMemoryEngine.shared
      case _ =>
        MaiBotMemoryEngine.shared
    }
  }
}
