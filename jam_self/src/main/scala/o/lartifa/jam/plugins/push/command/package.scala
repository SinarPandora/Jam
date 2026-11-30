package o.lartifa.jam.plugins.push

import o.lartifa.jam.database.schema.Tables
import o.lartifa.jam.database.{BlocksSql, SourceObserverRecord, SourceSubscriberRecord}
import o.lartifa.jam.model.ChatInfo
import zio.{Task, ZIO}
// sql.* 必须放最后：否则会把根包名 zio 盖成 zio.blocks.sql.zio
import zio.blocks.sql.*

/**
 * 通用方法
 * Author: sinar
 * 2022/6/13 23:36
 */
package object command {
  /**
   * 获取源观察者
   *
   * @param sourceType     源类型
   * @param sourceIdentity 源标识
   * @return 源观察者（可能存在）
   */
  private[command] def getObserver(sourceType: String, sourceIdentity: String): Task[Option[Tables.SourceObserverRow]] =
    BlocksSql.sharedTransactor.connect {
      sql"""
        SELECT * FROM source_observer
        WHERE source_type = $sourceType AND source_identity = $sourceIdentity
        LIMIT 1
      """.query[SourceObserverRecord]
    }.map(_.headOption.map(SourceObserverRecord.toRow))

  /**
   * 获取源订阅者
   *
   * @param sourceType     源类型
   * @param sourceIdentity 源标识
   * @param chatInfo       会话信息
   * @return 源订阅者（可能存在）
   */
  private[command] def getSubscriber(sourceType: String, sourceIdentity: String, chatInfo: ChatInfo): Task[Option[Tables.SourceSubscriberRow]] = {
    val ChatInfo(chatType, chatId) = chatInfo
    getObserver(sourceType, sourceIdentity).flatMap {
      case Some(observer) =>
        BlocksSql.sharedTransactor.connect {
          sql"""
            SELECT * FROM source_subscriber
            WHERE source_id = ${observer.id} AND chat_id = $chatId AND chat_type = $chatType
            LIMIT 1
          """.query[SourceSubscriberRecord]
        }.map(_.headOption.map(SourceSubscriberRecord.toRow))
      case None => ZIO.none
    }
  }
}