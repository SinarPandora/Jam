package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task
import scala.util.Try

/**
 * 真·戳一戳指令
 *
 * Author: sinar
 * 2020/12/27 02:03
 */
case class Poke(qId: RenderStrTemplate) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    qId.execute().map { id =>
      reply(Cq.Poke(Try(id.toLong).getOrElse(throw ExecutionException("群员QQ号不正确"))))
    }.unit
}