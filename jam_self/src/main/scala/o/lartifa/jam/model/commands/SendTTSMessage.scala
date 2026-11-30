package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.cq.Cq
import zio.Task

/**
 * TTS（文本转语音）指令
 *
 * Author: sinar
 * 2020/12/27 02:03
 */
case class SendTTSMessage(message: RenderStrTemplate) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    message.execute().map(text => reply(Cq.Tts(text))).unit
}