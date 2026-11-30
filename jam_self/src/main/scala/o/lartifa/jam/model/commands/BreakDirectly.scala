package o.lartifa.jam.model.commands

import o.lartifa.jam.cool.qq.listener.base.ExitCodes
import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 打断当前执行
 *
 * Author: sinar
 * 2021/6/13 18:29
 */
object BreakDirectly extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt(break[Unit](ExitCodes.Break))
}