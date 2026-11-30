package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task

/**
 * 分享链接
 *
 * Author: sinar
 * 2020/12/27 02:03
 */
case class ShareURL(url: RenderStrTemplate, title: RenderStrTemplate, content: RenderStrTemplate, image: RenderStrTemplate)
    extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    for {
      u <- url.execute()
      t <- title.execute()
      c <- content.execute()
      i <- image.execute()
    } yield reply(Cq.Share(u, t, c, i))
}