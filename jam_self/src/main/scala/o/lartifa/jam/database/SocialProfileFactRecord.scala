package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `social_profile_facts` 行：人物卡下的稳定印象条目。
 * scope=global 跨群可见；scope=chat 仅 source_chat 会话可见。
 * memoryTier=hot 进日常座位图；cold 长期档案，开口前按关键词唤醒。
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
  scope: String = "global",
  sourceChat: String = "",
  memoryTier: String = "hot",
  confirmCount: Int = 1,
)

object SocialProfileFactRecord {
  implicit val schema: Schema[SocialProfileFactRecord] = Schema.derived
}
