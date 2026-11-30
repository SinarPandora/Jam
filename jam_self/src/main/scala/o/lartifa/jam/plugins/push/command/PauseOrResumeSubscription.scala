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
 * 暂停或恢复订阅
 *
 * Author: sinar
 * 2022/6/9 00:28
 */
object PauseOrResumeSubscription extends Command[Unit] {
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
      isPausedOpt <- context.tempVars.get("isPaused")
      _ <- (sourceTypeOpt, sourceIdentityOpt, isPausedOpt) match {
        case (Some(sourceType), Some(sourceIdentity), Some(isPausedStr)) =>
          getSubscriber(sourceType, sourceIdentity, context.chatInfo).flatMap {
            case Some(subscriber) =>
              val isPaused = isPausedStr.toBoolean
              BlocksSqlFutures.toFuture {
                BlocksSqlFutures.transactor.connect {
                  sql"""
                    UPDATE source_subscriber SET is_paused = $isPaused WHERE id = ${subscriber.id}
                  """.update
                }.map { _ =>
                  reply(if (isPaused) "已暂停订阅⏸" else "已恢复订阅▶️")
                }
              }
            case None =>
              reply(Prompts.SubscriptionNotExist)
              Future.unit
          }
        case _ => Future.unit
      }
    } yield ()
  }
}
