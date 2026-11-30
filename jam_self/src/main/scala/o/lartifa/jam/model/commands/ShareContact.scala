package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task
import scala.util.Try

/**
 * 分享聊天
 *
 * Author: sinar
 * 2020/12/27 02:03
 */
case class ShareContact(qId: RenderStrTemplate, contactType: Cq.ContactType) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    qId.execute().map { id =>
      reply(Cq.Contact(Try(id.toLong).getOrElse(throw ExecutionException(s"分享的聊天ID不合法：$id")), contactType))
    }.unit
}

object ShareContact {

  sealed abstract class ShareType(val str: String)

  case object Group extends ShareType("群聊")

  case object Friend extends ShareType("好友")

}