package o.lartifa.jam.model.commands

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.{CommandExecuteContext, VarKey}
import zio.Task

/**
 * 变量删除指令
 *
 * Author: sinar
 * 2020/1/4 00:35
 */
case class VarDel(varKey: VarKey) extends Command[Boolean] {
  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    FutureBridge(varKey.delete)
}