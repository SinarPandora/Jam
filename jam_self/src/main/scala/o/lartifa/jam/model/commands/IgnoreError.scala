package o.lartifa.jam.model.commands

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.commands.IgnoreError.logger
import o.lartifa.jam.model.{CommandExecuteContext, Executable}
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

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
        ZIO.succeed {
          logger.error(e)
          "出现错误"
        }
    }
}

object IgnoreError {
  private val logger: HyLogger = JamContext.loggerFactory.get().getLogger(IgnoreError.getClass)
}