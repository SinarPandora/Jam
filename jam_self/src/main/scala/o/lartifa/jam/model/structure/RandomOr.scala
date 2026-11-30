package o.lartifa.jam.model.structure

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.{Task, ZIO}
import scala.util.Random

/**
 * 随机 Or 结构
 * Author: sinar
 * 2020/1/4 19:23 
 */
case class RandomOr(commands: List[Command[_]]) extends Command[Boolean] {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    Random.shuffle(commands).head.execute().as(true)
}