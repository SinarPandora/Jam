package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.{Task, ZIO}

/**
 * QQ 动画骰子指令
 *
 * Author: sinar
 * 2020/12/27 02:04
 */
object QQDice extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt(reply(Cq.Dice)).unit
}