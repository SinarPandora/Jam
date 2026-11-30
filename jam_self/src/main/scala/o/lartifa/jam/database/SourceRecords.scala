package o.lartifa.jam.database

import o.lartifa.jam.database.schema.Tables
import zio.blocks.schema.Schema

import java.sql.Timestamp
import java.time.LocalDateTime

/**
 * 源订阅相关行（#43 Blocks SQL）
 */
final case class SourceObserverRecord(
  id: Long,
  sourceIdentity: String,
  sourceType: String,
  createTime: LocalDateTime,
  isPaused: Boolean = false,
)

object SourceObserverRecord {
  implicit val schema: Schema[SourceObserverRecord] = Schema.derived

  def toRow(r: SourceObserverRecord): Tables.SourceObserverRow =
    Tables.SourceObserverRow(
      id = r.id,
      sourceIdentity = r.sourceIdentity,
      sourceType = r.sourceType,
      createTime = Timestamp.valueOf(r.createTime),
      isPaused = r.isPaused,
    )
}

final case class SourceSubscriberRecord(
  id: Long,
  chatId: Long,
  chatType: String,
  sourceId: Long,
  isPaused: Boolean = false,
  lastKey: String = "INIT",
  lastUpdateTime: LocalDateTime,
  createTime: LocalDateTime,
)

object SourceSubscriberRecord {
  implicit val schema: Schema[SourceSubscriberRecord] = Schema.derived

  def toRow(r: SourceSubscriberRecord): Tables.SourceSubscriberRow =
    Tables.SourceSubscriberRow(
      id = r.id,
      chatId = r.chatId,
      chatType = r.chatType,
      sourceId = r.sourceId,
      isPaused = r.isPaused,
      lastKey = r.lastKey,
      lastUpdateTime = Timestamp.valueOf(r.lastUpdateTime),
      createTime = Timestamp.valueOf(r.createTime),
    )
}

/** 列表订阅用的 join 投影 */
final case class SourceSubListRow(sourceType: String, sourceIdentity: String, isPaused: Boolean)

object SourceSubListRow {
  implicit val schema: Schema[SourceSubListRow] = Schema.derived
}
