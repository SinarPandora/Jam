package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.LlmChatConfig

/** 话题卡开口硬门禁；是否接话另走 ReplyJudge。 */
final class TopicCardReplyGate(
  state: SessionGateState = SessionGateState.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends SharedReplyGate(state, () => cfg().replyGate)

object TopicCardReplyGate {
  val shared: TopicCardReplyGate = new TopicCardReplyGate()
}
