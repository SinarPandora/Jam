package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.{CommandExecuteContext, Executable}
import zio.{Cause, Task, ZIO}

/**
 * 忽略错误
 * 只会忽略预期的异常（ExecutionException）
 *
 * Author: sinar
 * 2020/11/1 12:05
 */
case class IgnoreError(command: Executable[_]) extends Command[Any] {
  override def execute()(implicit context: CommandExecuteContext): Task[Any] =
    command.execute().catchSome {
      case e: ExecutionException =>
        ZIO.logErrorCause("指令执行出现错误（已忽略）", Cause.fail(e)).as("出现错误")
    }
}
