package o.lartifa.jam.model.commands

import o.lartifa.jam.cool.qq.listener.base.ExitCodes
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.ExecutableCommand.Type
import zio.{Task, ZIO}

import java.security.SecureRandom

/**
 * Author: sinar
 * 2020/1/4 12:37
 */
case class ExecutableCommand(frequency: Type, command: Command[_]) extends Command[Option[_]] {

  val possibility: Int = (frequency: @unchecked) match {
    case ExecutableCommand.ALWAYS      => 100
    case ExecutableCommand.RARELY      => 25
    case ExecutableCommand.SOMETIME    => 50
    case ExecutableCommand.VERY_RARELY => 2
  }

  override def execute()(implicit context: CommandExecuteContext): Task[Option[_]] =
    if (ExecutableCommand.ALWAYS == frequency || isExecutable) {
      command.execute().map(Some.apply)
    } else {
      ZIO.attempt(break[Option[_]](ExitCodes.DueToProb))
    }

  def isExecutable: Boolean = new SecureRandom().nextInt(100) < possibility
}

object ExecutableCommand {

  sealed class Type

  case object ALWAYS extends Type

  case object RARELY extends Type

  case object SOMETIME extends Type

  case object VERY_RARELY extends Type

  object Constant {
    val ALWAYS: String = "总是"
    val RARELY: String = "很少"
    val SOMETIME: String = "偶尔"
    val VERY_RARELY: String = "极少"
  }

}