package o.lartifa.jam.onebot.protocol.api

import o.lartifa.jam.onebot.cq.ForwardExpand

/**
 * 领域出站 Bot API（#38 + #48）：消息 + 群管 + 查询 + NapCat 会实现的旧 `$api` 余面。
 * 不含 cookies/csrf/restart/录音/匿名/VIP。Lambda `$api` 与 `JamContext.apiClient` 均绑此表面。
 *
 * Author: sinar
 * 2026/11/28
 */
trait BotApi {

  // --- 消息 ---
  def sendPrivateMsg(userId: Long, message: String, autoEscape: Boolean = false): Long
  def sendGroupMsg(groupId: Long, message: String, autoEscape: Boolean = false): Long
  def deleteMsg(messageId: Long): Unit
  def getMsg(messageId: Long): Option[StoredMessage]
  /**
   * 展开合并转发（NapCat / OneBot `get_forward_msg`）。
   * @param id CQ:forward 的 id（部分实现也接受 message_id）
   */
  def getForwardMsg(id: String): List[ForwardExpand.Node]
  def sendLike(userId: Long, times: Long = 1L): Unit

  // --- 群管 ---
  def setGroupBan(groupId: Long, userId: Long, durationSeconds: Long): Unit
  def setGroupWholeBan(groupId: Long, enable: Boolean): Unit
  def setGroupKick(groupId: Long, userId: Long, rejectFurtherRequest: Boolean = false): Unit
  def setGroupCard(groupId: Long, userId: Long, card: String): Unit
  def setGroupAdmin(groupId: Long, userId: Long, enable: Boolean): Unit
  def setGroupLeave(groupId: Long, dismiss: Boolean = false): Unit
  def setGroupSpecialTitle(groupId: Long, userId: Long, specialTitle: String, duration: Long = -1L): Unit

  // --- 请求（与 OutboundGateway 对齐，供脚本） ---
  def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit
  def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String = ""): Unit

  // --- 查询 ---
  def getLoginInfo(): Option[LoginInfo]
  def getStrangerInfo(userId: Long, noCache: Boolean = false): Option[StrangerInfo]
  def getGroupInfo(groupId: Long, noCache: Boolean = false): Option[GroupInfo]
  def getGroupMemberInfo(groupId: Long, userId: Long, noCache: Boolean = false): Option[GroupMemberInfo]
  /** 形状对齐旧 ReturnData：Lambda 读 `.status` / `.data`。 */
  def getGroupMemberList(groupId: Long): QueryList[GroupMemberInfo]
  def getFriendList(): List[FriendInfo]
  def getGroupList(): List[GroupSummary]

  // --- NapCat 会实现的旧 IcqHttpApi 余面（#48）---
  def sendGroupNotice(groupId: Long, content: String, image: String = ""): Unit
  def getGroupNotices(groupId: Long): List[GroupNotice]
  def canSendImage(): Boolean
  def canSendRecord(): Boolean
  def getStatus(): BotRuntimeStatus
  def getVersionInfo(): Option[VersionInfo]
}

/**
 * 查询列表的 Groovy 兼容壳（旧 `$api.getGroupMemberList` 的 `.data` / `.status`）。
 */
final class QueryList[A](val data: List[A], val status: String = "ok") {
  /** Groovy `$api` 走 JavaBean `getData()`，需要 `java.util.List` 才能 `.each`。 */
  def getData: java.util.List[A] = {
    import scala.jdk.CollectionConverters.*
    data.asJava
  }
  def getStatus: String = status
  def isEmpty: Boolean = data.isEmpty
  def nonEmpty: Boolean = data.nonEmpty
}

final case class LoginInfo(userId: Long, nickname: String)

final case class StrangerInfo(
  userId: Long,
  nickname: String,
  sex: String = "unknown",
  age: Int = 0,
)

final case class GroupInfo(groupId: Long, groupName: String)

final case class GroupMemberInfo(
  userId: Long,
  nickname: String,
  card: String = "",
  sex: String = "unknown",
  age: Int = 0,
  role: String = "member",
  unfriendly: Boolean = false,
  groupId: Long = 0L,
) {
  def getUserId: Long = userId
  def getNickname: String = nickname
  def getCard: String = card
  def getSex: String = sex
  def getAge: Int = age
  def getRole: String = role
  def getGroupId: Long = groupId
  def displayName: String =
    Option(card).map(_.trim).filter(_.nonEmpty)
      .orElse(Option(nickname).map(_.trim).filter(_.nonEmpty))
      .getOrElse(userId.toString)
}

final case class FriendInfo(userId: Long, nickname: String = "", remark: String = "")

final case class GroupSummary(groupId: Long, groupName: String = "")

/** `get_msg`（NapCat 字段：raw_message / user_id / 可选 group_id）。 */
final case class StoredMessage(
  messageId: Long,
  time: Long = 0L,
  messageType: String = "",
  realId: Long = 0L,
  userId: Long = 0L,
  groupId: Long = 0L,
  rawMessage: String = "",
  nickname: String = "",
) {
  def getMessageId: Long = messageId
  def getTime: Long = time
  def getMessageType: String = messageType
  def getUserId: Long = userId
  def getGroupId: Long = groupId
  def getRawMessage: String = rawMessage
  def getNickname: String = nickname
}

/** `_get_group_notice`（NapCat：notice_id / sender_id / publish_time / message.text）。 */
final case class GroupNotice(
  noticeId: String,
  senderId: Long = 0L,
  publishTime: Long = 0L,
  text: String = "",
) {
  def getNoticeId: String = noticeId
  def getSenderId: Long = senderId
  def getPublishTime: Long = publishTime
  def getText: String = text
}

final case class BotRuntimeStatus(online: Boolean = false, good: Boolean = false) {
  def getOnline: Boolean = online
  def isGood: Boolean = good
}

final case class VersionInfo(
  appName: String = "",
  appVersion: String = "",
  protocolVersion: String = "",
) {
  def getAppName: String = appName
  def getAppVersion: String = appVersion
  def getProtocolVersion: String = protocolVersion
}
