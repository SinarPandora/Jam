package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.GroupMemberKickNotice

/**
 * 群员被踢
 *
 * Author: sinar
 * 2021/7/9 22:27
 */
case class MemberKickEvent(event: GroupMemberKickNotice)
  extends CQEvent(Events.MemberKick.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)

  override val data: Map[String, String] = GroupNoticeData.fields(
    groupId = event.groupId,
    memberKey = "群员QQ",
    memberQq = event.userId,
    operatorKey = "操作者QQ",
    operatorQq = event.operatorId,
    postType = event.postType,
    noticeType = event.noticeType,
    subType = event.subType,
    time = event.time,
  )
}
