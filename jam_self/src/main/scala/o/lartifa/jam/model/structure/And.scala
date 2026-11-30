package o.lartifa.jam.model.structure

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.{Task, ZIO}

/**
 * And 结构
 * Author: sinar
 * 2020/1/4 19:15
 */
case class And(commands: List[Command[_]]) extends Command[Boolean] {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    ZIO.foreachDiscard(commands)(_.execute()).as(true)
}