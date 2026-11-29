package o.lartifa.jam.onebot.protocol.event

import o.lartifa.jam.onebot.domain.*
import zio.blocks.schema.*

/**
 * 入站通知 JSON → NoticeEvent。
 * 热路径 poke / 群员增减；#44 接通踢 / 被踢 / 撤回 / 群文件。其余 UnhandledNotice。
 *
 * Author: sinar
 * 2026/11/28
 */
object NoticeEventCodec {

  def tryDecode(rawJson: String): Option[NoticeEvent] =
    rawJson.fromJson[WireNoticeEvent] match {
      case Left(_) => None
      case Right(wire) =>
        if (wire.post_type != "notice") None
        else Some(toDomain(wire))
    }

  def toDomain(wire: WireNoticeEvent): NoticeEvent =
    wire.notice_type match {
      case "notify" if wire.sub_type.contains("poke") =>
        wire.group_id match {
          case Some(gid) =>
            wire.target_id
              .map { tid =>
                GroupPokeNotice(
                  postType = wire.post_type,
                  noticeType = wire.notice_type,
                  selfId = wire.self_id,
                  userId = wire.user_id,
                  time = wire.time,
                  subType = wire.sub_type,
                  groupId = gid,
                  targetId = tid,
                )
              }
              .getOrElse(unhandled(wire))
          case None =>
            wire.target_id
              .map { tid =>
                FriendPokeNotice(
                  postType = wire.post_type,
                  noticeType = wire.notice_type,
                  selfId = wire.self_id,
                  userId = wire.user_id,
                  time = wire.time,
                  subType = wire.sub_type,
                  targetId = tid,
                )
              }
              .getOrElse(unhandled(wire))
        }
      case "group_increase" =>
        wire.group_id
          .map { gid =>
            GroupMemberIncreaseNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              operatorId = wire.operator_id.getOrElse(0L),
            )
          }
          .getOrElse(unhandled(wire))
      case "group_decrease" =>
        decodeGroupDecrease(wire)
      case "group_recall" =>
        (wire.group_id, wire.message_id) match {
          case (Some(gid), Some(mid)) =>
            GroupRecallNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              operatorId = wire.operator_id.getOrElse(wire.user_id),
              messageId = mid,
            )
          case _ => unhandled(wire)
        }
      case "friend_recall" =>
        wire.message_id
          .map { mid =>
            FriendRecallNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              messageId = mid,
            )
          }
          .getOrElse(unhandled(wire))
      case "group_upload" =>
        wire.group_id
          .map { gid =>
            val f = wire.file
            GroupFileUploadNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              fileId = f.flatMap(_.id).getOrElse(""),
              fileName = f.flatMap(_.name).getOrElse(""),
              fileSize = f.flatMap(_.size).getOrElse(0L),
            )
          }
          .getOrElse(unhandled(wire))
      case _ => unhandled(wire)
    }

  private def decodeGroupDecrease(wire: WireNoticeEvent): NoticeEvent =
    wire.group_id match {
      case None => unhandled(wire)
      case Some(gid) =>
        val operatorId = wire.operator_id.getOrElse(0L)
        wire.sub_type.getOrElse("") match {
          case "kick" =>
            GroupMemberKickNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              operatorId = operatorId,
            )
          case "kick_me" =>
            SelfKickedNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              operatorId = operatorId,
            )
          case _ =>
            GroupMemberDecreaseNotice(
              postType = wire.post_type,
              noticeType = wire.notice_type,
              selfId = wire.self_id,
              userId = wire.user_id,
              time = wire.time,
              subType = wire.sub_type,
              groupId = gid,
              operatorId = operatorId,
            )
        }
    }

  private def unhandled(wire: WireNoticeEvent): UnhandledNotice =
    UnhandledNotice(
      postType = wire.post_type,
      noticeType = wire.notice_type,
      selfId = wire.self_id,
      userId = wire.user_id,
      time = wire.time,
      subType = wire.sub_type,
      groupId = wire.group_id,
    )
}
