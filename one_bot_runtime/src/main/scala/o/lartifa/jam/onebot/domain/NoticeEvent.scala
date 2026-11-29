package o.lartifa.jam.onebot.domain

/**
 * 业务侧通知事件。
 * 热路径：poke / 群员增减。#44：踢 / 被踢 / 撤回 / 群文件。
 * #55：NapCat 会推的其余 notice。NapCat 不推的 notify（含旧荣耀/运气王）仍走 UnhandledNotice。
 *
 * Author: sinar
 * 2026/11/26
 */
sealed trait NoticeEvent {
  def postType: String
  def noticeType: String
  def selfId: Long
  def userId: Long
  def time: Long
  def subType: Option[String]

  /** 多账号去重的会话桶（群号或对方 QQ）。 */
  def scopeId: String

  /** 多账号去重用的内容指纹（不含 time）。 */
  def contentKey: String
}

final case class FriendPokeNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  targetId: Long,
) extends NoticeEvent {
  def scopeId: String = userId.toString
  def contentKey: String = s"friend_poke|$userId|$targetId|$noticeType"
}

final case class GroupPokeNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  targetId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_poke|$groupId|$userId|$targetId|$noticeType"
}

final case class GroupMemberIncreaseNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_inc|$groupId|$userId|$operatorId|${subType.getOrElse("")}"
}

final case class GroupMemberDecreaseNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_dec|$groupId|$userId|$operatorId|${subType.getOrElse("")}"
}

final case class GroupMemberKickNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_kick|$groupId|$userId|$operatorId"
}

final case class SelfKickedNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"kick_me|$groupId|$operatorId"
}

final case class FriendRecallNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  messageId: Long,
) extends NoticeEvent {
  def scopeId: String = userId.toString
  def contentKey: String = s"friend_recall|$userId|$messageId"
}

final case class GroupRecallNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
  messageId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_recall|$groupId|$userId|$operatorId|$messageId"
}

final case class GroupFileUploadNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  fileId: String,
  fileName: String,
  fileSize: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_upload|$groupId|$userId|$fileId"
}

final case class GroupDisbandNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"disband|$groupId|$operatorId"
}

final case class GroupAdminNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_admin|$groupId|$userId|${subType.getOrElse("")}"
}

final case class GroupBanNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
  duration: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_ban|$groupId|$userId|$operatorId|${subType.getOrElse("")}|$duration"
}

final case class GroupCardNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  cardNew: String,
  cardOld: String,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_card|$groupId|$userId|$cardNew|$cardOld"
}

final case class GroupEssenceNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  operatorId: Long,
  senderId: Long,
  messageId: Long,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"essence|$groupId|$messageId|${subType.getOrElse("")}"
}

final case class GroupTitleNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  title: String,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"title|$groupId|$userId|$title"
}

final case class GroupNameNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  nameNew: String,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"group_name|$groupId|$nameNew"
}

final case class FriendAddNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
) extends NoticeEvent {
  def scopeId: String = userId.toString
  def contentKey: String = s"friend_add|$userId"
}

final case class ProfileLikeNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  operatorNick: String,
  times: Long,
) extends NoticeEvent {
  def scopeId: String = userId.toString
  def contentKey: String = s"profile_like|$userId|$times"
}

final case class GroupEmojiLikeNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  messageId: Long,
  added: Boolean,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"emoji_like|$groupId|$messageId|$added|$userId"
}

final case class InputStatusNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  statusText: String,
) extends NoticeEvent {
  def scopeId: String = if (groupId > 0) groupId.toString else userId.toString
  def contentKey: String = s"input|$scopeId|$userId"
}

final case class GrayTipNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Long,
  messageId: Long,
  content: String,
) extends NoticeEvent {
  def scopeId: String = groupId.toString
  def contentKey: String = s"gray_tip|$groupId|$messageId|$userId"
}

final case class OnlineFileNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  peerId: Long,
) extends NoticeEvent {
  def scopeId: String = peerId.toString
  def contentKey: String = s"online_file|$noticeType|$peerId|${subType.getOrElse("")}"
}

final case class BotOfflineNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  tag: String,
  message: String,
) extends NoticeEvent {
  def scopeId: String = selfId.toString
  def contentKey: String = s"bot_offline|$selfId|$tag"
}

/** 已识别为 notice、但 NapCat 不推或字段不够，不进入业务监听。 */
final case class UnhandledNotice(
  postType: String,
  noticeType: String,
  selfId: Long,
  userId: Long,
  time: Long,
  subType: Option[String],
  groupId: Option[Long],
) extends NoticeEvent {
  def scopeId: String = groupId.getOrElse(userId).toString
  def contentKey: String =
    s"unhandled|$noticeType|${groupId.getOrElse(0L)}|$userId|${subType.getOrElse("")}"
}
