package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.GroupRecallNotice

import java.sql.Timestamp

/**
 * 群聊撤回
 *
 * Author: sinar
 * 2021/7/9 22:42
 */
case class GroupRecallEvent(event: GroupRecallNotice)
  extends CQEvent(Events.GroupRecall.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)

  override lazy val data: Map[String, String] = Map(
    "群ID" -> event.groupId.toString,
    "群QQ" -> event.groupId.toString,
    "群名" -> EventEnrichment.groupName(event.groupId),
    "发送者QQ" -> event.userId.toString,
    "操作者QQ" -> event.operatorId.toString,
    "消息ID" -> event.messageId.toString,
    "事件类型" -> event.postType,
    "通知类型" -> event.noticeType,
    "会话ID" -> event.groupId.toString,
    "发送时间" -> new Timestamp(event.time * 100).toString,
  )
}
