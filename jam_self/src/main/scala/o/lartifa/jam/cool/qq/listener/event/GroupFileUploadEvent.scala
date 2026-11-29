package o.lartifa.jam.cool.qq.listener.event

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.patterns.ContentMatcher.Events
import o.lartifa.jam.onebot.domain.GroupFileUploadNotice

import java.sql.Timestamp

/**
 * 群文件上传
 *
 * Author: sinar
 * 2021/7/9 22:42
 */
case class GroupFileUploadEvent(event: GroupFileUploadNotice)
  extends CQEvent(Events.GroupFileUpload.name, event.userId) {
  override val chatInfo: ChatInfo = ChatInfo(MessageType.GROUP, event.groupId)

  override val data: Map[String, String] = Map(
    "群ID" -> event.groupId.toString,
    "群QQ" -> event.groupId.toString,
    "群名" -> EventEnrichment.groupName(event.groupId),
    "发送者QQ" -> event.userId.toString,
    "文件ID" -> event.fileId,
    "文件名" -> event.fileName,
    "文件大小" -> event.fileSize.toString,
    "事件类型" -> event.postType,
    "通知类型" -> event.noticeType,
    "会话ID" -> event.groupId.toString,
    "发送时间" -> new Timestamp(event.time * 100).toString,
  )
}
