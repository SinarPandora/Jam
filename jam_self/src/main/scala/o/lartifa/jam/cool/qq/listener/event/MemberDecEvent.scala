package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.config.BotConfig
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.GroupMemberDecreaseNotice

/**
 * 群员减少事件
 *
 * Author: sinar
 * 2021/7/9 22:27
 */
case class MemberDecEvent(event: GroupMemberDecreaseNotice)
  extends CQEvent(Events.MemberDec.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)

  override val willNotResponse: Boolean = event.userId == BotConfig.qID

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
