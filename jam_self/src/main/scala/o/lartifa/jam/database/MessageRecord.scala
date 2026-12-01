package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `message_records` 行（#43 Blocks SQL）。列名由 Schema 推成 snake_case。
 * `timestamp` 对应库里的 `timestamp without time zone`。
 *
 * Author: sinar
 * 2026/11/30
 */
final case class MessageRecord(
  id: Long,
  message: String = "",
  messageId: Long = 0L,
  messageType: String = "",
  messageSubType: String = "",
  postType: String = "",
  rawMessage: String = "",
  selfId: Long = 0L,
  senderId: Long = 0L,
  groupId: Long = -1L,
  font: Long = 0L,
  /** 入库时的群名片 / QQ 昵称；旧行可能为空 */
  senderName: String = "",
  timestamp: LocalDateTime,
)

object MessageRecord {
  // jam_self 仍开 3.0-migration，用 implicit 而非 given
  implicit val schema: Schema[MessageRecord] = Schema.derived
}
