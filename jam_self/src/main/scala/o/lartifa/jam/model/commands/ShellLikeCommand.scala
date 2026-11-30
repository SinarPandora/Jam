package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import zio.Task

/**
 * 需实时处理参数的指令（复杂指令）
 *
 * Author: sinar
 * 2021/7/3 19:24
 */
abstract class ShellLikeCommand(prefixes: String*) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] = {
    val msg = context.eventMessage.message
    val content = prefixes.find(msg.startsWith).map(msg.stripPrefix).getOrElse(msg).trim
    content.split("\\s+").toList match {
      case "help" :: Nil => help()
      case "帮助" :: Nil => help()
      case "" :: Nil     => this.execute(Nil)
      case args          => this.execute(args)
    }
  }

  def execute(args: List[String])(implicit context: CommandExecuteContext): Task[Unit]

  def help()(implicit context: CommandExecuteContext): Task[Unit]
}
