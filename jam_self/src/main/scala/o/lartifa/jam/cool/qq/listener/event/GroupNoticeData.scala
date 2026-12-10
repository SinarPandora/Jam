package o.lartifa.jam.cool.qq.listener.event

import java.sql.Timestamp

/**
 * 群员进群、退群、被踢共用的会话字段。成员和操作者的键名由调用方传入。
 */
object GroupNoticeData {

  def fields(
    groupId: Long,
    memberKey: String,
    memberQq: Long,
    operatorKey: String,
    operatorQq: Long,
    postType: String,
    noticeType: String,
    subType: Option[String],
    time: Long,
  ): Map[String, String] =
    Map(
      "群ID" -> groupId.toString,
      "群QQ" -> groupId.toString,
      "群名" -> EventEnrichment.groupName(groupId),
      memberKey -> memberQq.toString,
      operatorKey -> operatorQq.toString,
      "事件类型" -> postType,
      "通知类型" -> noticeType,
      "事件子类型" -> subType.getOrElse(""),
      "会话ID" -> groupId.toString,
      "发送时间" -> new Timestamp(time * 100).toString,
    )
}
