package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `person_note_facts` 行：按 QQ 拆开的人物印象条目。
 */
final case class PersonNoteFactRecord(
  id: Long,
  senderId: Long = 0L,
  content: String = "",
  kind: String = "preference",
  source: String = "auto",
  lastConfirmedAt: LocalDateTime,
  createdAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object PersonNoteFactRecord {
  implicit val schema: Schema[PersonNoteFactRecord] = Schema.derived
}
