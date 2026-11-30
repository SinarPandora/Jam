package o.lartifa.jam.cool.qq.listener.posthandle

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.common.config.BotConfig
import o.lartifa.jam.common.util.{FutureBridge, TriBoolValue}
import o.lartifa.jam.cool.qq.listener.listenerCommonPool
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.{DropInDream, RenderStrTemplate}
import zio.{Task, ZIO}

import scala.concurrent.ExecutionContext

/**
 * 在任何情况下进行联想回复
 *
 * Author: sinar
 * 2021/6/13 03:53
 */
object AssociatedReplyAll extends PostHandleTask("联想回复（匹配后）", TriBoolValue.Both) {
  private val atMe: String = Cq.At(BotConfig.qID).toCq

  override def execute(event: ChatMessage, contextOpt: Option[CommandExecuteContext]): Task[Unit] = {
    implicit val context: CommandExecuteContext = contextOpt.getOrElse(CommandExecuteContext(event))
    val msg = event.message.replaceAll("\\s+", "")
    if (msg.startsWith(atMe)) {
      FutureBridge(DropInDream(RenderStrTemplate(msg)).execute()(context, ZioRuntime.executionContext))
    } else {
      ZIO.unit
    }
  }
}
