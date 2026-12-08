package o.lartifa.jam.llm.memory

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.topic_card.TopicCardMemoryEngine
import o.lartifa.jam.pool.JamContext

/**
 * 会话工作记忆入口：固定话题卡。
 * 若配置里仍写着已退役的 `memory.engine`，启动时告警后仍跑话题卡。
 */
object MemoryEngines {

  def current(cfg: () => LlmChatConfig = () => LlmChatConfig.config): MemoryEngine = {
    warnIfLegacyEngineConfigured()
    if (cfg().embeddingModel.isBlank) {
      val logger = JamContext.loggerFactory.get().getLogger(MemoryEngines.getClass)
      logger.warning("embedding_model 为空：话题卡将退回按时间取最近条目")
    }
    TopicCardMemoryEngine.shared
  }

  /** 配置里若还留着已删引擎名，打一次告警（不改行为）。 */
  private[memory] def warnIfLegacyEngineConfigured(): Unit = {
    LlmChatConfig.legacyEngineNameInConfig.foreach { name =>
      val logger = JamContext.loggerFactory.get().getLogger(MemoryEngines.getClass)
      logger.warning(
        s"memory.engine=$name 已退役，闲聊固定走话题卡；请删掉该配置项后发 !R",
      )
    }
  }
}
