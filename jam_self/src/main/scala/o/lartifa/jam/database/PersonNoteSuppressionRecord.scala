package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `person_note_suppressions` 行：退役/精确删后的抑制墓碑。
 */
final case class PersonNoteSuppressionRecord(
  id: Long,
  senderId: Long = 0L,
  needle: String = "",
  createdAt: LocalDateTime,
  expiresAt: LocalDateTime,
)

object PersonNoteSuppressionRecord {
  implicit val schema: Schema[PersonNoteSuppressionRecord] = Schema.derived
}
