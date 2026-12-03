package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `social_pending_profiles` 行：被群友口头介绍但暂未绑定 QQ 号的待认领人物草稿。
 */
final case class SocialPendingProfileRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = 0L,
  name: String = "",
  aliases: String = "",
  facts: String = "",
  introducerQq: Long = 0L,
  relationHint: String = "",
  status: String = "pending",
  claimedQq: Option[Long] = None,
  createdAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object SocialPendingProfileRecord {
  implicit val schema: Schema[SocialPendingProfileRecord] = Schema.derived
}
