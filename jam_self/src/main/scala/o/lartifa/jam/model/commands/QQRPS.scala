package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.{Task, ZIO}

/**
 * QQ 猜拳
 *
 * Author: sinar
 * 2020/12/27 02:16
 */
object QQRPS extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt(reply(Cq.Rps)).unit
}