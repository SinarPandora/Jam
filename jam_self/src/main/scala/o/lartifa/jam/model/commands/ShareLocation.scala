package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.{Task, ZIO}

/**
 * 分享地理位置
 *
 * Author: sinar
 * 2020/12/27 02:35
 */
case class ShareLocation(lat: RenderStrTemplate, lon: RenderStrTemplate, title: RenderStrTemplate, content: RenderStrTemplate)
    extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    for {
      latV <- lat.execute()
      lonV <- lon.execute()
      titleV <- title.execute()
      contentV <- content.execute()
      _ <- ZIO.attempt {
        val _lat = latV.toDouble
        val _lon = lonV.toDouble
        reply(Cq.Location(_lat, _lon, titleV, contentV))
      }.mapError {
        case _: NumberFormatException => ExecutionException("经度或维度数值格式错误")
        case other                    => other
      }
    } yield ()
}