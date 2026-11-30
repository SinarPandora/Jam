package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `person_notes` 行（JAM-59 M3）。
 */
final case class PersonNoteRecord(
  id: Long,
  senderId: Long = 0L,
  note: String = "",
  updatedAt: LocalDateTime,
)

object PersonNoteRecord {
  implicit val schema: Schema[PersonNoteRecord] = Schema.derived
}
