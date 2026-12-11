package o.lartifa.jam.model.commands

import better.files.File
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.SendMessage.Type
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.pool.JamContext
import zio.{Cause, Task, ZIO}

import java.util.Base64
import scala.util.{Failure, Success, Try}

/**
 * 指令：发送回复消息
 *
 * Author: sinar
 * 2020/1/3 23:05
 */
case class SendMessage(`type`: Type, template: RenderStrTemplate) extends Command[Boolean] {

  override def execute()(implicit context: CommandExecuteContext): Task[Boolean] =
    `type` match {
      case SendMessage.SEND_TEXT  => sendTextMessage()
      case SendMessage.SEND_PIC   => sendPic()
      case SendMessage.SEND_AUDIO => sendAudio()
    }

  private def sendTextMessage()(implicit context: CommandExecuteContext): Task[Boolean] =
    template.execute().map { message =>
      if (context.muteTextReply) {
        val text = Option(message).map(_.trim).filter(_.nonEmpty)
        text.foreach(context.mutedTexts += _)
        true
      } else {
        Try(reply(message)).map(_ => true).getOrElse(false)
      }
    }

  private def sendPic()(implicit context: CommandExecuteContext): Task[Boolean] =
    template.execute().map { message =>
      val content = new Cq.MessageBuilder().add({
        val lowCaseName = message.toLowerCase
        if (lowCaseName.startsWith("http://") || lowCaseName.startsWith("https://") || lowCaseName.contains("data/image") || lowCaseName.contains("data\\image")) {
          Cq.Image(message)
        } else {
          val bytes = Try(File(message).byteArray).getOrElse(throw ExecutionException(s"图片文件获取失败，地址：$message"))
          Cq.ImageBase64(Base64.getEncoder.encodeToString(bytes))
        }
      }).toString
      Try(reply(content)) match {
        case Failure(exception) =>
          JamContext.runZIO(ZIO.logErrorCause(
            "图片发送可能失败，请检查是否图片较大或地址不正确",
            Cause.fail(exception),
          ))
          false
        case Success(_) => true
      }
    }

  private def sendAudio()(implicit context: CommandExecuteContext): Task[Boolean] =
    template.execute().map { message =>
      val audioMessage = new Cq.MessageBuilder().add(Cq.Record(message)).toString
      Try(reply(audioMessage)) match {
        case Failure(exception) =>
          JamContext.runZIO(ZIO.logErrorCause(
            "语音发送可能失败，请检查是否语音文件较大或尝试将语音文件放在对应后端的 /data/record 目录下",
            Cause.fail(exception),
          ))
          false
        case Success(_) => true
      }
    }
}

object SendMessage {

  sealed abstract class Type

  case object SEND_TEXT extends Type

  case object SEND_PIC extends Type

  case object SEND_AUDIO extends Type

  object Constant {
    val SEND_TEXT: String = "回复"
    val SEND_PIC: String = "发送"
    val SEND_AUDIO: String = "说"
  }

}
