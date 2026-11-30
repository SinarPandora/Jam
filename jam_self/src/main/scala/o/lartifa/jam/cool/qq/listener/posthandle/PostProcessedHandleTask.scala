package o.lartifa.jam.cool.qq.listener.posthandle

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.common.util.{FutureBridge, TriBoolValue}
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Command
import zio.Task

/**
 * 在消息被捕获处理后的后置任务
 * 此时后置任务相当于一个空返回指令
 *
 * Author: sinar
 * 2021/6/12 21:43
 */
abstract class PostProcessedHandleTask(name: String) extends PostHandleTask(name, TriBoolValue.True)
  with Command[Unit] {
  override def execute(event: ChatMessage, contextOpt: Option[CommandExecuteContext]): Task[Unit] =
    FutureBridge(this.execute()(contextOpt.get, ZioRuntime.executionContext))
}
