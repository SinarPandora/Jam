package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.SelfKickedNotice

import java.sql.Timestamp

/**
 * 被踢出群聊（NapCat kick_me：user_id 为登录号）。
 *
 * Author: sinar
 * 2021/7/9 22:27
 */
case class SelfBeKickEvent(event: SelfKickedNotice)
  extends CQEvent(Events.SelfBeKick.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)

  override val willNotResponse: Boolean = false

  override val data: Map[String, String] = Map(
    "群ID" -> event.groupId.toString,
    "群QQ" -> event.groupId.toString,
    "群名" -> EventEnrichment.groupName(event.groupId),
    "操作者QQ" -> event.operatorId.toString,
    "事件类型" -> event.postType,
    "通知类型" -> event.noticeType,
    "事件子类型" -> event.subType.getOrElse(""),
    "会话ID" -> event.groupId.toString,
    "发送时间" -> new Timestamp(event.time * 100).toString,
  )
}
