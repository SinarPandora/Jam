package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.Task
import scala.util.Random

/**
 * 随机执行指令
 *
 * Author: sinar
 * 2020/1/4 17:05
 */
case class RandomGoto(stepIds: List[Long], amount: Int) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    OneByOne(List.from(Random.shuffle(stepIds)).take(amount), inOrder = false).execute()
}