package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

final case class BotScheduleRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = -1L,
  dueAt: LocalDateTime,
  message: String = "",
  status: String = "pending",
  createdAt: LocalDateTime,
)

object BotScheduleRecord {
  implicit val schema: Schema[BotScheduleRecord] = Schema.derived
}
