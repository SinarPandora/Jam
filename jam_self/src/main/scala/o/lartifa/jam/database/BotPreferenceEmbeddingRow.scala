package o.lartifa.jam.database

import zio.blocks.schema.Schema

/**
 * `bot_preferences` 活跃条目的向量文本行（PG 用 `embedding::text` 读取；H2 单测优雅降级跳过）。
 */
final case class BotPreferenceEmbeddingRow(
  topicKey: String = "",
  embeddingText: String = "",
)

object BotPreferenceEmbeddingRow {
  implicit val schema: Schema[BotPreferenceEmbeddingRow] = Schema.derived
}
