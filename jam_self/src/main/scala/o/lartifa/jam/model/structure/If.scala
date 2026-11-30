package o.lartifa.jam.model.structure

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.conditions.Condition
import o.lartifa.jam.model.{CommandExecuteContext, Executable}
import zio.{Task, ZIO}

/**
 * If 结构
 *
 * Author: sinar
 * 2020/1/4 19:05
 */
case class If(condition: Condition, command: Executable[_]) extends LogicStructure {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] = {
    implicit val exec: scala.concurrent.ExecutionContext = context.executionContext
    FutureBridge(condition.isMatched).flatMap {
      case true  => command.execute().as(true)
      case false => ZIO.succeed(false)
    }
  }
}