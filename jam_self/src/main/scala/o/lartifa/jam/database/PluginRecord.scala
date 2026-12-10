package o.lartifa.jam.database

import zio.blocks.schema.Schema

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
) {
  /** Groovy/Lambda：兼容原 PluginsRow.`package` / getPackage。 */
  def `package`: String = packageName

  def getPackage: String = packageName
}

object PluginRecord {
  implicit val schema: Schema[PluginRecord] = Schema.derived
}
