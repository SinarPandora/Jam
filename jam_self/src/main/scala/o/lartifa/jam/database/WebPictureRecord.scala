package o.lartifa.jam.database

import o.lartifa.jam.database.schema.Tables
import zio.blocks.schema.Schema

/**
 * `web_pictures` 行（#43 Blocks SQL）
 */
final case class WebPictureRecord(
  pid: Long = -1L,
  uid: Long = -1L,
  title: String = "无标题",
  author: String = "未知作者",
  url: String = "",
  isR18: Boolean = false,
  width: Int = -1,
  height: Int = -1,
  tags: String = "",
  base64Data: Option[String] = None,
)

object WebPictureRecord {
  implicit val schema: Schema[WebPictureRecord] = Schema.derived

  def toWebPicturesRow(row: WebPictureRecord): Tables.WebPicturesRow =
    Tables.WebPicturesRow(
      pid = row.pid,
      uid = row.uid,
      title = row.title,
      author = row.author,
      url = row.url,
      isR18 = row.isR18,
      width = row.width,
      height = row.height,
      tags = row.tags,
      base64Data = row.base64Data,
    )
}
