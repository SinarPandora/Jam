package o.lartifa.jam.model.commands
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 全体禁言指令
 *
 * Author: sinar
 * 2020/1/24 00:26 
 */
case class GroupWholeBan(isBan: Boolean) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt {
      val ChatInfo(chatType, chatId) = context.chatInfo
      if (chatType != MessageType.GROUP) throw ExecutionException(s"尝试在非群聊中使用全体禁言，聊天类型：$chatType，QQ：$chatId")
      JamContext.apiClient.setGroupWholeBan(chatId, isBan)
    }
}