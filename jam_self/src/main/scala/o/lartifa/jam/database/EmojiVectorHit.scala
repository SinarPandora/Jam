package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class EmojiVectorHit(
  payload: String,
  distance: Double,
)

object EmojiVectorHit {
  implicit val schema: Schema[EmojiVectorHit] = Schema.derived
}
