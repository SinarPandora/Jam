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
  /**
   * 近景注入时：只保留「最新一张卡」前后若干分钟内的同伴卡。
   * 用来挡住刚翻篇、但仍在 recall_top_k 里的旧话题。0 = 不裁。
   */
  freshestClusterSlackMinutes: Int = 1,
  /**
   * 近窗 / 话题卡近景闲置硬切（小时）。距今超过该时长的原文与卡不注入；
   * 上一句人类消息也超此时长则整段近窗清空。0 = 关闭。回顾路径不受影响。
   */
  nearIdleHours: Int = 24,
  /**
   * 高相关旧话题卡穿透近景闲置硬切的最低语义相似度。
   * ≤0 或 ≥1 时关闭穿透。
   */
  deepRecallMinScore: Double = 0.52,
  /** 穿透通道最多带回的历史话题卡张数。 */
  deepRecallMaxCards: Int = 2,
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

/** A 区最近活跃话题内存快照：供裁判软信号与 C 区零 API 向量匹配。 */
private[topic_card] final case class ActiveTopicSnapshot(
  title: String,
  participants: String,
  messageCount: Int,
  lastActiveAtMs: Long,
  embedding: Option[Array[Float]],
  botParticipated: Boolean = false,
)
