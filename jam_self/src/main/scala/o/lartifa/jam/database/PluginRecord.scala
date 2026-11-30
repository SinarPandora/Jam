package o.lartifa.jam.database

import o.lartifa.jam.database.schema.Tables
import zio.blocks.schema.Schema

import java.sql.Timestamp
import java.time.LocalDateTime

/**
 * `plugins` 行（#43 Blocks SQL）。查询时把 `"package"` 别名为 `package_name`。
 */
final case class PluginRecord(
  id: Long,
  name: String,
  keywords: String = "",
  author: String,
  packageName: String,
  installDate: LocalDateTime,
  isEnabled: Boolean = false,
  version: BigDecimal = BigDecimal("0.1"),
)

object PluginRecord {
  implicit val schema: Schema[PluginRecord] = Schema.derived

  def toPluginsRow(row: PluginRecord): Tables.PluginsRow =
    Tables.PluginsRow(
      id = row.id,
      name = row.name,
      keywords = row.keywords,
      author = row.author,
      `package` = row.packageName,
      installDate = Timestamp.valueOf(row.installDate),
      isEnabled = row.isEnabled,
      version = row.version,
    )
}
