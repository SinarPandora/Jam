package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.llm.memory.net_sense.NetSenseSettings
import o.lartifa.jam.llm.memory.social.SocialSettings

import java.time.LocalDateTime

/** topic_card 引擎配置（安全默认值）。 */
final case class TopicCardSettings(
  contextSize: Int = 20,
  batchSize: Int = 8,
  batchIdleMs: Long = 25_000L,
  mergeWindowMs: Long = 7_200_000L,
  maxMergeCandidates: Int = 6,
  recallTopK: Int = 3,
  minSemanticScore: Double = 0.32,
  semanticWeight: Double = 0.72,
  recencyWeight: Double = 0.28,
  recencyHalfLifeHours: Double = 12.0,
  maxPromptChars: Int = 800,
  recapMaxPromptChars: Int = 1800,
  recapMaxCards: Int = 12,
  recapMaxTokens: Int = 360,
  recapMaxChars: Int = 450,
  drainTimeoutMs: Long = 4_000L,
  social: SocialSettings = SocialSettings(),
  preference: o.lartifa.jam.llm.memory.preference.PreferenceSettings =
    o.lartifa.jam.llm.memory.preference.PreferenceSettings(),
  netSense: NetSenseSettings = NetSenseSettings(),
)

final case class IncomingLine(
  messageId: Long,
  senderId: Long,
  senderName: String,
  text: String,
  atMs: Long,
  isBot: Boolean = false,
)

sealed trait TopicCardAction

object TopicCardAction {
  final case class UpdateCard(
    id: Long,
    title: String,
    summary: String,
    participants: List[String],
    messageCountDelta: Int,
  ) extends TopicCardAction

  final case class CreateCard(
    title: String,
    summary: String,
    participants: List[String],
    messageCount: Int,
  ) extends TopicCardAction
}

final case class RecapRange(
  label: String,
  start: LocalDateTime,
  end: LocalDateTime,
)
