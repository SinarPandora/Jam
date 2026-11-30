package o.lartifa.jam.model

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.pool.JamContext

/**
 * 会话信息结构体
 *
 * Author: sinar
 * 2020/1/14 22:46
 */
case class ChatInfo(chatType: String, chatId: Long) {
  override def toString: String = s"聊天类型：$chatType，会话 ID：$chatId"

  def serialize: String = s"${chatType}_$chatId"
}

object ChatInfo {

  def apply(serializeStr: String): ChatInfo = {
    parseKey(serializeStr).getOrElse {
      val Array(chatType, chatId) = serializeStr.split("_")
      new ChatInfo(chatType, chatId.toLong)
    }
  }

  /** 解析 `private_123` / `group_456`；非法键返回 None */
  def parseKey(raw: String): Option[ChatInfo] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { s =>
      val idx = s.lastIndexOf('_')
      if (idx <= 0 || idx >= s.length - 1) Option.empty
      else {
        val chatType = s.substring(0, idx)
        val idStr = s.substring(idx + 1)
        idStr.toLongOption.map(id => new ChatInfo(chatType, id))
      }
    }

  def apply(chatType: String, chatId: Long): ChatInfo = new ChatInfo(chatType, chatId)

  def apply(eventMessage: ChatMessage): ChatInfo =
    eventMessage match {
      case message: GroupMessage =>
        new ChatInfo(message.messageType, message.groupId)
      case message: PrivateMessage =>
        new ChatInfo(MessageType.PRIVATE, message.senderId)
      case null => None
    }

  object None extends ChatInfo(MessageType.NONE, -1L)
  object Group extends ChatInfo(MessageType.GROUP, -1L)
  object Private extends ChatInfo(MessageType.PRIVATE, -1L)

  implicit class ChatInfoReply(chatInfo: ChatInfo) {
    /**
     * 发送消息
     *
     * @param obj 消息对象
     * @return message_id，失败为 -1
     */
    def sendMsg(obj: Any): Long = {
      val client = JamContext.apiClient
      chatInfo.chatType match {
        case MessageType.PRIVATE => client.sendPrivateMsg(chatInfo.chatId, obj.toString)
        case MessageType.GROUP => client.sendGroupMsg(chatInfo.chatId, obj.toString)
      }
    }
  }
}
