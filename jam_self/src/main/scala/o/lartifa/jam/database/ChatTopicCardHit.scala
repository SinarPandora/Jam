package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `chat_topic_cards` 向量召回结果：业务列 + 余弦距离。
 */
final case class ChatTopicCardHit(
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
  distance: Double,
)

object ChatTopicCardHit {
  implicit val schema: Schema[ChatTopicCardHit] = Schema.derived
}
