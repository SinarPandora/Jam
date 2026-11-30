package o.lartifa.jam.plugins.picbot

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.Task

import scala.concurrent.Future

/**
 * 设置图片等级指令
 *
 * Author: sinar
 * 2020/7/12 15:00
 */
case class SetPicRating(enableR18: Boolean) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] = {
    implicit val exec: scala.concurrent.ExecutionContext = context.executionContext
    FutureBridge {
      CONFIG_ALLOWED_R18.updateOrElseSet(enableR18.toString).flatMap { _ =>
        if (enableR18) CONFIG_MODE.updateOrElseSet(ONLY.str).map(_ => ())
        else Future.unit
      }
    }
  }
}