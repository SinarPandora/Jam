package o.lartifa.jam.plugins.push.command

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.database.BlocksSqlFutures
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.commands.Command
import zio.Task
import zio.blocks.sql.*

import scala.concurrent.{ExecutionContext, Future}

/**
 * 创建订阅
 *
 * Author: sinar
 * 2022/6/8 23:05
 */
object CreateSubscription extends Command[Unit] {
  /**
   * 执行
   *
   * @param context 执行上下文
   * @param exec    异步上下文
   * @return 异步返回执行结果
   */
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    FutureBridge(run(context)(ZioRuntime.executionContext))

  private def run(context: CommandExecuteContext)(implicit exec: ExecutionContext): Future[Unit] = {
    implicit val ctx: CommandExecuteContext = context
    for {
      sourceTypeOpt <- context.tempVars.get("sourceType")
      sourceIdentityOpt <- context.tempVars.get("sourceIdentity")
      _ <- (sourceTypeOpt, sourceIdentityOpt) match {
        case (Some(sourceType), Some(sourceIdentity)) =>
          for {
            obsId <- getOrCreateObserver(sourceType, sourceIdentity)
            exist <- BlocksSqlFutures.toFuture {
              BlocksSqlFutures.transactor.connect {
                sql"""
                  SELECT COUNT(*) FROM source_subscriber
                  WHERE source_id = $obsId
                    AND chat_id = ${context.chatInfo.chatId}
                    AND chat_type = ${context.chatInfo.chatType}
                """.query[Long]
              }.map(_.headOption.exists(_ > 0))
            }
            _ <-
              if (exist) {
                reply("源已被订阅🤔")
                Future.unit
              } else {
                BlocksSqlFutures.toFuture {
                  BlocksSqlFutures.transactor.connect {
                    sql"""
                      INSERT INTO source_subscriber (source_id, chat_id, chat_type)
                      VALUES ($obsId, ${context.chatInfo.chatId}, ${context.chatInfo.chatType})
                    """.update
                  }.map { _ =>
                    reply(
                      """订阅成功！🎉（消息将在稍后开始推送）
                        |----------------------
                        |你可以发送 .订阅 列表
                        |来查看当前聊天的订阅信息""".stripMargin)
                  }
                }
              }
          } yield ()
        case _ => Future.unit
      }
    } yield ()
  }

  /**
   * 获取或创建源观察者
   *
   * @param sourceType     源类型
   * @param sourceIdentity 源标识
   * @return 观察者 ID
   */
  def getOrCreateObserver(sourceType: String, sourceIdentity: String): Future[Long] = {
    implicit val exec: ExecutionContext = ZioRuntime.executionContext
    getObserver(sourceType, sourceIdentity).flatMap {
      case Some(observer) => Future.successful(observer.id)
      case None =>
        BlocksSqlFutures.toFuture {
          BlocksSqlFutures.transactor.connect {
            sql"""
              INSERT INTO source_observer (source_type, source_identity)
              VALUES ($sourceType, $sourceIdentity)
              RETURNING id
            """.query[Long]
          }.map(_.head)
        }
    }
  }
}
