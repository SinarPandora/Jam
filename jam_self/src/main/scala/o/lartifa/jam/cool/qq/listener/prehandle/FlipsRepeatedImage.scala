package o.lartifa.jam.cool.qq.listener.prehandle

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.plugins.filppic.MessageImageUtil
import o.lartifa.jam.pool.{JamContext, ThreadPools}
import zio.{Task, ZIO}

/**
 * Author: sinar
 * 2020/8/29 22:00
 */
object FlipsRepeatedImage extends PreHandleTask("反向复读图片") {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(FlipsRepeatedImage.getClass)

  override def execute(event: ChatMessage): Task[Boolean] =
    FutureBridge(JamContext.messagePool.isPictureRepeat(event)).flatMap {
      case true =>
        FutureBridge(JamContext.messagePool.recordAPlaceholder(event, "捕获并翻转复读的图片")).map { _ =>
          ThreadPools.DEFAULT.execute(() => {
            logger.debug("准备翻转图片并发送")
            MessageImageUtil.getAndFlipImageFromMessage(event).map(_.toString).foreach(event.respond(_))
            logger.debug("翻转图片任务完成")
          })
          true
        }
      case false => ZIO.succeed(true)
    }
}
