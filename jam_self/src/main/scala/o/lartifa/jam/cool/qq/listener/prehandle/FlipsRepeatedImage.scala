package o.lartifa.jam.cool.qq.listener.prehandle

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.plugins.filppic.MessageImageUtil
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * Author: sinar
 * 2020/8/29 22:00
 */
object FlipsRepeatedImage extends PreHandleTask("反向复读图片") {
  override def execute(event: ChatMessage): Task[Boolean] =
    JamContext.messagePool.isPictureRepeat(event).flatMap {
      case true =>
        JamContext.messagePool.recordAPlaceholder(event, "捕获并翻转复读的图片").map { _ =>
          ZioRuntime.executionContext.execute(() => {
            JamContext.runZIO(ZIO.logDebug("准备翻转图片并发送"))
            MessageImageUtil.getAndFlipImageFromMessage(event).map(_.toString).foreach(event.respond(_))
            JamContext.runZIO(ZIO.logDebug("翻转图片任务完成"))
          })
          true
        }
      case false => ZIO.succeed(true)
    }
}
