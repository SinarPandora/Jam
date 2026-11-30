package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.Task

/**
 * 跳转执行指令
 *
 * Author: sinar
 * 2020/1/4 15:59
 */
case class GoTo(stepId: Long) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    context.stepPool.goto(stepId)
}