package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `chat_event_summaries` 行（JAM-91 第二刀）。
 */
final case class ChatEventSummaryRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = 0L,
  summary: String = "",
  createdAt: LocalDateTime,
)

object ChatEventSummaryRecord {
  implicit val schema: Schema[ChatEventSummaryRecord] = Schema.derived
}
