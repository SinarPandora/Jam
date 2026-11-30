package o.lartifa.jam.plugins.push.command

import o.lartifa.jam.database.BlocksSql
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.{Task, ZIO}
import zio.blocks.sql.*

/**
 * 暂停或恢复订阅
 *
 * Author: sinar
 * 2022/6/9 00:28
 */
object PauseOrResumeSubscription extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    run(context)

  private def run(context: CommandExecuteContext): Task[Unit] = {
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
              BlocksSql.sharedTransactor.connect {
                sql"""
                  UPDATE source_subscriber SET is_paused = $isPaused WHERE id = ${subscriber.id}
                """.update
              }.map { _ =>
                reply(if (isPaused) "已暂停订阅⏸" else "已恢复订阅▶️")
              }
            case None =>
              ZIO.succeed(reply(Prompts.SubscriptionNotExist))
          }
        case _ => ZIO.unit
      }
    } yield ()
  }
}