package o.lartifa.jam.model.commands

import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.cool.qq.listener.interactive.{Interactive, InteractiveSession}
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.Ask.{AnswererType, AnyBody}
import o.lartifa.jam.pool.StepPool
import zio.{Task, ZIO}

/**
 * 询问指令
 *
 * Author: sinar
 * 2020/9/27 10:26
 */
case class Ask(question: RenderStrTemplate, answererType: AnswererType, askMatchers: Map[String, Command[_]], defaultCallback: Option[Command[_]])
    extends Command[Unit]
    with Interactive {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    question.execute().flatMap { result =>
      ZIO.attempt {
        reply(result)
        interact(context.msgSender) { (session, event) =>
          if (answererType == AnyBody || event.senderId == context.eventMessage.senderId) {
            answer(session, event)
          }
        }
      }
    }

  private def answer(session: InteractiveSession, event: ChatMessage)(implicit context: CommandExecuteContext): Unit = {
    implicit val exec: scala.concurrent.ExecutionContext = context.executionContext
    askMatchers.find {
      case (key, _) => key.equalsIgnoreCase(event.message.trim)
    } match {
      case Some((_, command)) =>
        StepPool.taskToFuture(command.execute().unit).foreach(_ => session.release())
      case None =>
        defaultCallback.foreach { cmd =>
          StepPool.taskToFuture(cmd.execute().unit).foreach(_ => session.release())
        }
        if (defaultCallback.isEmpty) session.release()
    }
  }
}

object Ask {

  sealed abstract class AnswererType(val name: String)

  case object CurrentSender extends AnswererType("发送者")

  case object AnyBody extends AnswererType("任何人")

}