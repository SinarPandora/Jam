package o.lartifa.jam.database

import zio.blocks.schema.{Modifier, Schema}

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
) {
  /** Groovy/Lambda：兼容原 VariablesRow.`type` / getType。 */
  def `type`: String = valueType

  def getType: String = valueType
}

object VariableRecord {
  // jam_self 仍开 3.0-migration，用 implicit 而非 given
  implicit val schema: Schema[VariableRecord] = Schema.derived
}
