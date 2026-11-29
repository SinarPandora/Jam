package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.*

import java.sql.Timestamp

/**
 * #55：NapCat 会推、原先没有 SSDL 名的通知。没有对应脚本时监听器直接结束。
 *
 * Author: sinar
 * 2026/11/29
 */
case class GroupDisbandEvent(event: GroupDisbandNotice)
  extends CQEvent(Events.GroupDisband.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "操作者QQ" -> event.operatorId.toString)
}

case class GroupAdminSetEvent(event: GroupAdminNotice)
  extends CQEvent(Events.GroupAdminSet.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType)
}

case class GroupAdminUnsetEvent(event: GroupAdminNotice)
  extends CQEvent(Events.GroupAdminUnset.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType)
}

case class GroupBanEvent(event: GroupBanNotice)
  extends CQEvent(Events.GroupBan.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "操作者QQ" -> event.operatorId.toString,
      "禁言秒数" -> event.duration.toString)
}

case class GroupLiftBanEvent(event: GroupBanNotice)
  extends CQEvent(Events.GroupLiftBan.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "操作者QQ" -> event.operatorId.toString)
}

case class GroupCardChangeEvent(event: GroupCardNotice)
  extends CQEvent(Events.GroupCard.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "新名片" -> event.cardNew,
      "旧名片" -> event.cardOld)
}

case class GroupEssenceAddEvent(event: GroupEssenceNotice)
  extends CQEvent(Events.EssenceAdd.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.senderId, event.time, event.postType, event.noticeType, event.subType,
      "操作者QQ" -> event.operatorId.toString,
      "消息ID" -> event.messageId.toString)
}

case class GroupEssenceDeleteEvent(event: GroupEssenceNotice)
  extends CQEvent(Events.EssenceDelete.name, event.operatorId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.senderId, event.time, event.postType, event.noticeType, event.subType,
      "操作者QQ" -> event.operatorId.toString,
      "消息ID" -> event.messageId.toString)
}

case class GroupTitleEvent(event: GroupTitleNotice)
  extends CQEvent(Events.GroupTitle.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "头衔" -> event.title)
}

case class GroupNameEvent(event: GroupNameNotice)
  extends CQEvent(Events.GroupName.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "新群名" -> event.nameNew)
}

case class FriendAddEvent(event: FriendAddNotice)
  extends CQEvent(Events.FriendAdd.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.PRIVATE, event.userId)
  override val data: Map[String, String] =
    NoticeFields.person(event.userId, event.time, event.postType, event.noticeType, event.subType)
}

case class ProfileLikeEvent(event: ProfileLikeNotice)
  extends CQEvent(Events.ProfileLike.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.PRIVATE, event.userId)
  override val data: Map[String, String] =
    NoticeFields.person(event.userId, event.time, event.postType, event.noticeType, event.subType,
      "对方昵称" -> event.operatorNick,
      "赞次数" -> event.times.toString)
}

case class GroupEmojiLikeEvent(event: GroupEmojiLikeNotice)
  extends CQEvent(Events.EmojiLike.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "消息ID" -> event.messageId.toString,
      "动作" -> (if (event.added) "新增" else "取消"))
}

case class InputStatusEvent(event: InputStatusNotice)
  extends CQEvent(Events.InputStatus.name, event.userId) {
  override val chatInfo: ChatInfo =
    if (event.groupId > 0) ChatInfo(MessageType.GROUP, event.groupId)
    else ChatInfo(MessageType.PRIVATE, event.userId)
  override val data: Map[String, String] = {
    val base =
      if (event.groupId > 0)
        NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType)
      else
        NoticeFields.person(event.userId, event.time, event.postType, event.noticeType, event.subType)
    base + ("输入提示" -> event.statusText)
  }
}

case class GrayTipEvent(event: GrayTipNotice)
  extends CQEvent(Events.GrayTip.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)
  override val data: Map[String, String] =
    NoticeFields.group(event.groupId, event.userId, event.time, event.postType, event.noticeType, event.subType,
      "消息ID" -> event.messageId.toString,
      "灰字内容" -> event.content)
}

case class OnlineFileEvent(event: OnlineFileNotice)
  extends CQEvent(Events.OnlineFile.name, event.peerId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.PRIVATE, event.peerId)
  override val data: Map[String, String] =
    NoticeFields.person(event.peerId, event.time, event.postType, event.noticeType, event.subType)
}

case class BotOfflineEvent(event: BotOfflineNotice)
  extends CQEvent(Events.BotOffline.name, event.selfId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.PRIVATE, event.selfId)
  override val data: Map[String, String] =
    NoticeFields.person(event.selfId, event.time, event.postType, event.noticeType, event.subType,
      "离线说明" -> event.message)
}

private object NoticeFields {
  def group(
    groupId: Long,
    userId: Long,
    time: Long,
    postType: String,
    noticeType: String,
    subType: Option[String],
    extra: (String, String)*,
  ): Map[String, String] =
    Map(
      "群ID" -> groupId.toString,
      "群QQ" -> groupId.toString,
      "群名" -> EventEnrichment.groupName(groupId),
      "群员QQ" -> userId.toString,
      "事件类型" -> postType,
      "通知类型" -> noticeType,
      "事件子类型" -> subType.getOrElse(""),
      "会话ID" -> groupId.toString,
      "发送时间" -> new Timestamp(time * 100).toString,
    ) ++ extra

  def person(
    userId: Long,
    time: Long,
    postType: String,
    noticeType: String,
    subType: Option[String],
    extra: (String, String)*,
  ): Map[String, String] =
    Map(
      "发送者QQ" -> userId.toString,
      "事件类型" -> postType,
      "通知类型" -> noticeType,
      "事件子类型" -> subType.getOrElse(""),
      "会话ID" -> userId.toString,
      "发送时间" -> new Timestamp(time * 100).toString,
    ) ++ extra
}
