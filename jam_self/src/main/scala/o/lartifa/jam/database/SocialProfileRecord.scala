package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `social_profiles` 行（跨群共享人物卡）。
 */
final case class SocialProfileRecord(
  qqId: Long = 0L,
  preferredName: String = "",
  aliases: String = "",
  familiarity: Int = 10,
  affinity: Int = 0,
  stance: String = "",
  stanceSource: String = "auto",
  interactionCount: Int = 0,
  lastSeenAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object SocialProfileRecord {
  implicit val schema: Schema[SocialProfileRecord] = Schema.derived
}
