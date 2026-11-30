package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.{Task, ZIO}

/**
 * 私聊抖一抖指令
 *
 * Author: sinar
 * 2020/12/27 02:03
 */
object Shake extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt(reply(Cq.Shake)).unit
}