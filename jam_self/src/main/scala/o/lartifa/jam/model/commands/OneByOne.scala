package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 依次执行指令
 *
 * Author: sinar
 * 2020/1/16 23:59
 */
case class OneByOne(stepIds: List[Long], inOrder: Boolean = true) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] = {
    val pool = context.stepPool
    if (inOrder) ZIO.foreachDiscard(stepIds)(pool.goto)
    else ZIO.foreachParDiscard(stepIds)(pool.goto)
  }
}