package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 什么都，不做
 *
 * Author: sinar
 * 2020/1/4 16:07 
 */
object DoNoting extends Command[Boolean] {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] = ZIO.succeed(true)
}