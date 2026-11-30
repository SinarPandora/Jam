package o.lartifa.jam.plugins.push

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.database.schema.Tables
import o.lartifa.jam.database.{BlocksSqlFutures, SourceObserverRecord, SourceSubscriberRecord}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.*

import scala.concurrent.{ExecutionContext, Future}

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
  private[command] def getObserver(sourceType: String, sourceIdentity: String): Future[Option[Tables.SourceObserverRow]] =
    BlocksSqlFutures.toFuture {
      BlocksSqlFutures.transactor.connect {
        sql"""
          SELECT * FROM source_observer
          WHERE source_type = $sourceType AND source_identity = $sourceIdentity
          LIMIT 1
        """.query[SourceObserverRecord]
      }.map(_.headOption.map(SourceObserverRecord.toRow))
    }

  /**
   * 获取源订阅者
   *
   * @param sourceType     源类型
   * @param sourceIdentity 源标识
   * @param chatInfo       会话信息
   * @return 源订阅者（可能存在）
   */
  private[command] def getSubscriber(sourceType: String, sourceIdentity: String, chatInfo: ChatInfo): Future[Option[Tables.SourceSubscriberRow]] = {
    implicit val exec: ExecutionContext = ZioRuntime.executionContext
    val ChatInfo(chatType, chatId) = chatInfo
    getObserver(sourceType, sourceIdentity).flatMap {
      case Some(observer) =>
        BlocksSqlFutures.toFuture {
          BlocksSqlFutures.transactor.connect {
            sql"""
              SELECT * FROM source_subscriber
              WHERE source_id = ${observer.id} AND chat_id = $chatId AND chat_type = $chatType
              LIMIT 1
            """.query[SourceSubscriberRecord]
          }.map(_.headOption.map(SourceSubscriberRecord.toRow))
        }
      case None => Future.successful(None)
    }
  }
}
