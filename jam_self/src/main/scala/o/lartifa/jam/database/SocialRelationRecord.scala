package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `social_relations` 行：群友两两关系边（写入时强制 user_a < user_b）。
 * scope=chat 默认仅本群；多群印证或主人可升为 global。
 */
final case class SocialRelationRecord(
  id: Long,
  userA: Long = 0L,
  userB: Long = 0L,
  relation: String = "",
  evidenceCount: Int = 1,
  source: String = "auto",
  lastSeenAt: LocalDateTime,
  updatedAt: LocalDateTime,
  scope: String = "chat",
  sourceChat: String = "",
  seenChats: String = "",
)

object SocialRelationRecord {
  implicit val schema: Schema[SocialRelationRecord] = Schema.derived
}
