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
 * 删除订阅
 *
 * Author: sinar
 * 2022/6/9 00:27
 */
object DeleteSubscription extends Command[Unit] {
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
          getSubscriber(sourceType, sourceIdentity, context.chatInfo).flatMap {
            case Some(subscriber) =>
              for {
                _ <- BlocksSqlFutures.toFuture {
                  BlocksSqlFutures.transactor.connect {
                    sql"""DELETE FROM source_subscriber WHERE id = ${subscriber.id}""".update
                  }
                }
                _ <- BlocksSqlFutures.toFuture {
                  BlocksSqlFutures.transactor.connect {
                    sql"""
                      DELETE FROM source_observer obs
                      WHERE NOT EXISTS (
                        SELECT sub.id FROM source_subscriber sub WHERE source_id = obs.id
                      )
                    """.update
                  }
                }
              } yield reply("订阅已取消👋")
            case None =>
              reply(Prompts.SubscriptionNotExist)
              Future.unit
          }
        case _ => Future.unit
      }
    } yield ()
  }
}
