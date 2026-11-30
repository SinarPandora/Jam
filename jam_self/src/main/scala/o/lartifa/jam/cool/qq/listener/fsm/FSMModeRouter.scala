package o.lartifa.jam.cool.qq.listener.fsm

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import zio.{Task, ZIO}

object FSMModeRouter {

  /**
   * 监听消息
   *
   * @param event   消息对象
   * @param context 指令执行上下文
   */
  def forward(event: ChatMessage)(implicit context: CommandExecuteContext): Task[Boolean] = {
    val mode = modes.get(context.chatInfo)
    if (mode != null) {
      FutureBridge(mode.execute()(context, ZioRuntime.executionContext)).map {
        case Continue => false
        case UnBecome =>
          modes.remove(context.chatInfo)
          false
        case ContinueThenParseMessage => true
      }
    } else ZIO.succeed(true)
  }
}
