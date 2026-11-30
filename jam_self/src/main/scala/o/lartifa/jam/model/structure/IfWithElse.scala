package o.lartifa.jam.model.structure

import o.lartifa.jam.model.{CommandExecuteContext, Executable}
import zio.{Task, ZIO}

/**
 * If-Else 结构
 *
 * Author: sinar
 * 2020/1/4 19:10 
 */
case class IfWithElse(`if`: If, orElse: Executable[_]) extends LogicStructure {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    `if`.execute().flatMap {
      case false => orElse.execute().as(true)
      case true  => ZIO.succeed(false)
    }
}