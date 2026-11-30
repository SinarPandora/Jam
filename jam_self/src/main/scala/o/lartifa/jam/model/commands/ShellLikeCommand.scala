package o.lartifa.jam.model.commands

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.CommandExecuteContext
import zio.Task

import scala.concurrent.{ExecutionContext, Future}

/**
 * 需实时处理参数的指令（复杂指令）
 *
 * Author: sinar
 * 2021/7/3 19:24
 */
abstract class ShellLikeCommand(prefixes: String*) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] = {
    implicit val exec: ExecutionContext = context.executionContext
    val msg = context.eventMessage.message
    val content = prefixes.find(msg.startsWith).map(msg.stripPrefix).getOrElse(msg).trim
    content.split("\\s+").toList match {
      case "help" :: Nil => FutureBridge(help())
      case "帮助" :: Nil => FutureBridge(help())
      case "" :: Nil     => FutureBridge(this.execute(Nil))
      case args          => FutureBridge(this.execute(args))
    }
  }

  def execute(args: List[String])(implicit context: CommandExecuteContext, exec: ExecutionContext): Future[Unit]

  def help()(implicit context: CommandExecuteContext, exec: ExecutionContext): Future[Unit]
}