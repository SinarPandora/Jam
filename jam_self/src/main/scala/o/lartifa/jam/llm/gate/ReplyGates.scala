package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LLMChatConfig

/** 开口门禁入口：固定话题卡这一份。 */
object ReplyGates {

  def current(cfg: () => LLMChatConfig = () => LLMChatConfig.config): ReplyGate =
    TopicCardReplyGate.shared
}
