package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `chat_topic_cards` 行（不含向量列；召回带距离用 [[ChatTopicCardHit]]）。
 */
final case class ChatTopicCardRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = 0L,
  title: String = "",
  summary: String = "",
  participants: String = "",
  messageCount: Int = 1,
  firstMsgId: Long = 0L,
  lastMsgId: Long = 0L,
  startedAt: LocalDateTime,
  lastActiveAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object ChatTopicCardRecord {
  implicit val schema: Schema[ChatTopicCardRecord] = Schema.derived
}
