package o.lartifa.jam.database

import zio.blocks.schema.Schema

final case class ChatExpressionRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = -1L,
  situation: String = "",
  style: String = "",
  weight: Int = 1,
)

object ChatExpressionRecord {
  implicit val schema: Schema[ChatExpressionRecord] = Schema.derived
}
