package o.lartifa.jam.model.structure

import o.lartifa.jam.model.{CommandExecuteContext, Executable}
import zio.{Task, ZIO}

/**
 * 循环结构
 *
 * Author: sinar
 * 2020/1/4 21:47 
 */
case class Loop(executable: Executable[_], times: Int) extends LogicStructure {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    ZIO.foreachDiscard(0 until times)(_ => executable.execute()).as(true)
}