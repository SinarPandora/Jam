package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LlmChatConfig

/** topic_card 引擎的硬门禁参数；是否接话另走 ReplyJudge。 */
final class TopicCardReplyGate(
  state: SessionGateState = SessionGateState.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends SharedReplyGate(state, () => cfg().topicCardGate)

object TopicCardReplyGate {
  val shared: TopicCardReplyGate = new TopicCardReplyGate()
}
