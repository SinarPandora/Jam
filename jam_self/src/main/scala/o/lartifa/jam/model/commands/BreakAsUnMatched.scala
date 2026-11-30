package o.lartifa.jam.model.commands
import o.lartifa.jam.cool.qq.listener.base.ExitCodes
import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 打断当前执行，并标记为未捕获
 *
 * Author: sinar
 * 2021/6/13 18:26
 */
object BreakAsUnMatched extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt(break[Unit](ExitCodes.AsUnMatched))
}