package o.lartifa.jam.database

import zio.blocks.schema.Schema

import java.time.LocalDateTime

/**
 * `net_sense_terms` 行（不含向量列；H2 单测与 PG 生产共用）。
 * source: taught_by_user | nightly_extract | manual | legacy | web_search
 * confidence: 1～5
 */
final case class NetSenseTermRecord(
  id: Long,
  chatType: String = "",
  chatId: Long = -1L,
  term: String = "",
  aliases: String = "",
  meaning: String = "",
  usageHint: String = "",
  relatedTerms: String = "",
  source: String = "manual",
  confidence: Int = 3,
  hitCount: Int = 0,
  /** 抑制到期前不进近景、不被夜间自动重生；主人改词条会清掉 */
  suppressUntil: Option[LocalDateTime] = None,
  createdAt: LocalDateTime,
  updatedAt: LocalDateTime,
)

object NetSenseTermRecord {
  // jam_self 仍开 3.0-migration，用 implicit 而非 given
  implicit val schema: Schema[NetSenseTermRecord] = Schema.derived
}
