package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `bot_preferences` 行（不含向量列；H2 单测与 PG 生产共用）。
 * valence: -100..100；engagement: 0..100；origin: innate|master|learned。
 */
final case class BotPreferenceRecord(
  id: Long,
  topic: String = "",
  topicKey: String = "",
  keywords: String = "",
  valence: Int = 0,
  engagement: Int = 0,
  reason: String = "",
  origin: String = "learned",
  status: String = "active",
  suppressUntil: Option[LocalDateTime] = None,
  mentionCount: Int = 0,
  lastTriggeredAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object BotPreferenceRecord {
  implicit val schema: Schema[BotPreferenceRecord] = Schema.derived
}
