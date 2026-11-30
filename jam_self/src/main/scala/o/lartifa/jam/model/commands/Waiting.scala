package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.{Duration, Task, ZIO}

/**
 * 等待
 *
 * Author: sinar
 * 2020/1/5 14:29 
 */
case class Waiting(sec: Int) extends Command[Boolean] {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    ZIO.sleep(Duration.fromSeconds(sec.toLong)).as(true)
}