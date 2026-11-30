package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.{CommandExecuteContext, VarKey}
import zio.{Task, ZIO}
import scala.util.matching.Regex

/**
 * 捕获匹配内容参数
 *
 * Author: sinar
 * 2020/7/25 10:47
 */
case class CatchParameters(regex: Regex, varKeys: Seq[(VarKey, Int)]) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
  for {
    result <- ZIO.attempt(
      regex.findFirstMatchIn(context.eventMessage.message).getOrElse(throw ExecutionException("没有匹配到捕获变量")),
    )
    _ <- ZIO.foreachDiscard(varKeys) { case (key, idx) =>
      FutureBridge(key.updateOrElseSet(result.group(idx + 1)))
    }
  } yield ()
}