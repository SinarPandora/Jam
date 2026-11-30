package o.lartifa.jam.model.commands

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.{CommandExecuteContext, Executable, VarKey}
import zio.Task

/**
 * 保存指令执行结果
 *
 * Author: sinar
 * 2020/7/18 01:50
 */
case class ThenSaveTo(command: Executable[_], key: VarKey) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    command.execute().flatMap(result => FutureBridge(key.updateOrElseSet(ThenSaveTo.render(result))).unit)
}

object ThenSaveTo {
  /** 将指令执行结果转为要保存的文本 */
  private[jam] def render(result: Any): String = result match {
    case true      => "是"
    case false     => "否"
    case ()        => "没有值"
    case other     => other.toString
  }
}