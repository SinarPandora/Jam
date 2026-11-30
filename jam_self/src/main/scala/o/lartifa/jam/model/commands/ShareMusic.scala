package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task
import scala.util.Try

/**
 * 分享音乐
 *
 * Author: sinar
 * 2020/12/27 14:20
 */
case class ShareMusic(mId: RenderStrTemplate, sourceType: Cq.MusicSource) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    mId.execute().map { id =>
      reply(Cq.Music(Try(id.toInt).getOrElse(throw ExecutionException("分享音乐ID不合法")), sourceType))
    }.unit
}

object ShareMusic {

  sealed abstract class SourceType(val str: String)

  case object QQ extends SourceType("QQ")

  case object Netease extends SourceType("网易")

  case object XM extends SourceType("虾米")

}