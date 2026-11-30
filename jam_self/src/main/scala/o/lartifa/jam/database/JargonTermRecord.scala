package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class JargonTermRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = -1L,
  term: String = "",
  meaning: String = "",
  weight: Int = 1,
)

object JargonTermRecord {
  implicit val schema: Schema[JargonTermRecord] = Schema.derived
}
