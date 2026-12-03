package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * 带距离的喜好召回行（生产 pgvector；单测可不走向量路径）。
 */
final case class BotPreferenceHit(
  id: Long,
  topic: String = "",
  topicKey: String = "",
  keywords: String = "",
  valence: Int = 0,
  engagement: Int = 0,
  reason: String = "",
  origin: String = "learned",
  status: String = "active",
  mentionCount: Int = 0,
  lastTriggeredAt: LocalDateTime,
  updatedAt: LocalDateTime,
  distance: Double = 1.0,
)

object BotPreferenceHit {
  implicit val schema: Schema[BotPreferenceHit] = Schema.derived
}
