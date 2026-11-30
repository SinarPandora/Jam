package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class ExpressionVectorHit(
  situation: String,
  style: String,
  weight: Int,
  distance: Double,
)

object ExpressionVectorHit {
  implicit val schema: Schema[ExpressionVectorHit] = Schema.derived
}
