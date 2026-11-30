package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class EmojiSemanticRecord(
  id: Long,
  keyword: String = "",
  payload: String = "",
  weight: Int = 1,
)

object EmojiSemanticRecord {
  implicit val schema: Schema[EmojiSemanticRecord] = Schema.derived
}
