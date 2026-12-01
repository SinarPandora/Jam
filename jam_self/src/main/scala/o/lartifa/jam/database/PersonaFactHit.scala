package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class PersonaFactHit(
  content: String,
  distance: Double,
)

object PersonaFactHit {
  implicit val schema: Schema[PersonaFactHit] = Schema.derived
}
