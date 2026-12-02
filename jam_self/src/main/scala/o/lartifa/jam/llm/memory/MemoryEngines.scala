package o.lartifa.jam.llm.memory

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.neuron.NeuronMemoryEngine
import o.lartifa.jam.llm.memory.topic_card.TopicCardMemoryEngine
import o.lartifa.jam.pool.JamContext

/**
 * 按 `llm_chat.memory.engine` 解析当前引擎（mai_bot | neuron | topic_card 互斥）。
 */
object MemoryEngines {

  val MaiBot: String = "mai_bot"
  val Neuron: String = "neuron"
  val TopicCard: String = "topic_card"

  def normalize(name: String): String = {
    val n = Option(name).map(_.trim.toLowerCase).getOrElse("")
    n match {
      case Neuron => Neuron
      case TopicCard | "topiccard" | "topic-card" => TopicCard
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
      case TopicCard =>
        if (cfg().embeddingModel.isBlank) {
          val logger = JamContext.loggerFactory.get().getLogger(MemoryEngines.getClass)
          logger.warning("memory.engine=topic_card 但 embedding_model 为空：将退回按时间取最近话题卡")
        }
        TopicCardMemoryEngine.shared
      case _ =>
        MaiBotMemoryEngine.shared
    }
}
