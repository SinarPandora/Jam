package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `social_profile_facts` 行：人物卡下的稳定印象条目。
 */
final case class SocialProfileFactRecord(
  id: Long,
  qqId: Long = 0L,
  kind: String = "preference",
  content: String = "",
  source: String = "auto",
  status: String = "active",
  suppressUntil: Option[LocalDateTime] = None,
  lastConfirmedAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object SocialProfileFactRecord {
  implicit val schema: Schema[SocialProfileFactRecord] = Schema.derived
}
