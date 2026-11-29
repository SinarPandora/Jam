package o.lartifa.jam.cool.qq.listener.posthandle

import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.common.util.TriBoolValue
import o.lartifa.jam.model.CommandExecuteContext
import zio.Task

/**
 * 在消息未被捕获时执行的后置任务
 *
 * Author: sinar
 * 2021/6/12 21:48
 */
abstract class PostUnProcessedHandleTask(name: String) extends PostHandleTask(name, TriBoolValue.False) {
  override def execute(event: ChatMessage, contextOpt: Option[CommandExecuteContext]): Task[Unit] =
    this.execute(event)

  def execute(event: ChatMessage): Task[Unit]
}
