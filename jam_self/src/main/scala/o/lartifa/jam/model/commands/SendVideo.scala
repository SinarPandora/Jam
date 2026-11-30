package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task

/**
 * 发送视频
 *
 * Author: sinar
 * 2020/12/27 02:48
 */
case class SendVideo(file: RenderStrTemplate) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    file.execute().map(path => reply(Cq.Video(path))).unit
}