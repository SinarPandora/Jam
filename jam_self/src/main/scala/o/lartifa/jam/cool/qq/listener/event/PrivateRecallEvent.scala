package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.FriendRecallNotice

import java.sql.Timestamp

/**
 * 私聊撤回
 *
 * Author: sinar
 * 2021/7/9 22:42
 */
case class PrivateRecallEvent(event: FriendRecallNotice)
  extends CQEvent(Events.PrivateRecall.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.PRIVATE, event.userId)

  override val data: Map[String, String] = Map(
    "发送者QQ" -> event.userId.toString,
    "消息ID" -> event.messageId.toString,
    "事件类型" -> event.postType,
    "通知类型" -> event.noticeType,
    "会话ID" -> event.userId.toString,
    "发送时间" -> new Timestamp(event.time * 100).toString,
  )
}
