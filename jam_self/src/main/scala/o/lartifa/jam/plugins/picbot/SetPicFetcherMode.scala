package o.lartifa.jam.plugins.picbot

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.Task

/**
 * 设置图片获取模式指令
 *
 * Author: sinar
 * 2020/7/12 15:02
 */
case class SetPicFetcherMode(mode: Mode) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] = {
    implicit val exec: scala.concurrent.ExecutionContext = context.executionContext
    FutureBridge(CONFIG_MODE.updateOrElseSet(mode.str).map(_ => ()))
  }
}