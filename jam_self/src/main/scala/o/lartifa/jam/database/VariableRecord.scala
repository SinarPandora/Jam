package o.lartifa.jam.database

import o.lartifa.jam.database.schema.Tables
import zio.blocks.schema.{Modifier, Schema}

import java.sql.Timestamp
import java.time.LocalDateTime

/**
 * `variables` 行（#43 Blocks SQL 窄竖切）。列名由 Schema 推成 snake_case；
 * `type` 为 SQL 关键字，用 rename 对齐库列。
 *
 * Author: sinar
 * 2026/11/30
 */
final case class VariableRecord(
  id: Long,
  name: String = "",
  chatType: String = "",
  chatId: Long = -1L,
  value: String = "",
  @Modifier.rename("type") valueType: String = "TEXT",
  lastUpdateDate: LocalDateTime,
)

object VariableRecord {
  // jam_self 仍开 3.0-migration，用 implicit 而非 given
  implicit val schema: Schema[VariableRecord] = Schema.derived

  /** 保持 VariablePool.listAll* 对外仍是 Slick 生成的 VariablesRow。 */
  def toVariablesRow(row: VariableRecord): Tables.VariablesRow =
    Tables.VariablesRow(
      id = row.id,
      name = row.name,
      chatType = row.chatType,
      chatId = row.chatId,
      value = row.value,
      `type` = row.valueType,
      lastUpdateDate = Timestamp.valueOf(row.lastUpdateDate),
    )
}
