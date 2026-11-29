package o.lartifa.jam.onebot.protocol.event

import o.lartifa.jam.onebot.domain.*
import zio.blocks.schema.*

/**
 * 入站通知 JSON → NoticeEvent。
 * #44：踢 / 被踢 / 撤回 / 群文件。#55：NapCat 会推的其余 notice。
 * NapCat 不推的 notify（含旧荣耀/运气王）仍 UnhandledNotice。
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
      case "notify" if wire.sub_type.contains("title") =>
        withGroup(wire) { gid =>
          GroupTitleNotice(
            postType = wire.post_type,
            noticeType = wire.notice_type,
            selfId = wire.self_id,
            userId = wire.user_id,
            time = wire.time,
            subType = wire.sub_type,
            groupId = gid,
            title = wire.title.getOrElse(""),
          )
        }
      case "notify" if wire.sub_type.contains("group_name") =>
        withGroup(wire) { gid =>
          GroupNameNotice(
            postType = wire.post_type,
            noticeType = wire.notice_type,
            selfId = wire.self_id,
            userId = wire.user_id,
            time = wire.time,
            subType = wire.sub_type,
            groupId = gid,
            nameNew = wire.name_new.getOrElse(""),
          )
        }
      case "notify" if wire.sub_type.contains("profile_like") =>
        val who = wire.operator_id.getOrElse(wire.user_id)
        ProfileLikeNotice(
          postType = wire.post_type,
          noticeType = wire.notice_type,
          selfId = wire.self_id,
          userId = who,
          time = wire.time,
          subType = wire.sub_type,
          operatorNick = wire.operator_nick.getOrElse(""),
          times = wire.times.getOrElse(1L),
        )
      case "notify" if wire.sub_type.contains("input_status") =>
        InputStatusNotice(
          postType = wire.post_type,
          noticeType = wire.notice_type,
          selfId = wire.self_id,
          userId = wire.user_id,
          time = wire.time,
          subType = wire.sub_type,
          groupId = wire.group_id.getOrElse(0L),
          statusText = wire.status_text.getOrElse(""),
        )
      case "notify" if wire.sub_type.contains("gray_tip") =>
        withGroup(wire) { gid =>
          GrayTipNotice(
            postType = wire.post_type,
            noticeType = wire.notice_type,
            selfId = wire.self_id,
            userId = wire.user_id,
            time = wire.time,
            subType = wire.sub_type,
            groupId = gid,
            messageId = wire.message_id.getOrElse(0L),
            content = wire.content.getOrElse(""),
          )
        }
      case "group_admin" =>
        wire.sub_type.getOrElse("") match {
          case sub @ ("set" | "unset") =>
            withGroup(wire) { gid =>
              GroupAdminNotice(
                postType = wire.post_type,
                noticeType = wire.notice_type,
                selfId = wire.self_id,
                userId = wire.user_id,
                time = wire.time,
                subType = Some(sub),
                groupId = gid,
              )
            }
          case _ => unhandled(wire)
        }
      case "group_ban" =>
        wire.sub_type.getOrElse("") match {
          case sub @ ("ban" | "lift_ban") =>
            withGroup(wire) { gid =>
              GroupBanNotice(
                postType = wire.post_type,
                noticeType = wire.notice_type,
                selfId = wire.self_id,
                userId = wire.user_id,
                time = wire.time,
                subType = Some(sub),
                groupId = gid,
                operatorId = wire.operator_id.getOrElse(0L),
                duration = wire.duration.getOrElse(0L),
              )
            }
          case _ => unhandled(wire)
        }
      case "group_card" =>
        withGroup(wire) { gid =>
          GroupCardNotice(
            postType = wire.post_type,
            noticeType = wire.notice_type,
            selfId = wire.self_id,
            userId = wire.user_id,
            time = wire.time,
            subType = wire.sub_type,
            groupId = gid,
            cardNew = wire.card_new.getOrElse(""),
            cardOld = wire.card_old.getOrElse(""),
          )
        }
      case "essence" =>
        wire.sub_type.getOrElse("add") match {
          case sub @ ("add" | "delete") =>
            withGroup(wire) { gid =>
              GroupEssenceNotice(
                postType = wire.post_type,
                noticeType = wire.notice_type,
                selfId = wire.self_id,
                userId = wire.sender_id.getOrElse(wire.user_id),
                time = wire.time,
                subType = Some(sub),
                groupId = gid,
                operatorId = wire.operator_id.getOrElse(0L),
                senderId = wire.sender_id.getOrElse(wire.user_id),
                messageId = wire.message_id.getOrElse(0L),
              )
            }
          case _ => unhandled(wire)
        }
      case "friend_add" =>
        FriendAddNotice(
          postType = wire.post_type,
          noticeType = wire.notice_type,
          selfId = wire.self_id,
          userId = wire.user_id,
          time = wire.time,
          subType = wire.sub_type,
        )
      case "group_msg_emoji_like" =>
        withGroup(wire) { gid =>
          GroupEmojiLikeNotice(
            postType = wire.post_type,
            noticeType = wire.notice_type,
            selfId = wire.self_id,
            userId = wire.user_id,
            time = wire.time,
            subType = wire.sub_type,
            groupId = gid,
            messageId = wire.message_id.getOrElse(0L),
            added = wire.is_add.getOrElse(true),
          )
        }
      case "online_file_send" | "online_file_receive" =>
        val peer = wire.peer_id.getOrElse(wire.user_id)
        OnlineFileNotice(
          postType = wire.post_type,
          noticeType = wire.notice_type,
          selfId = wire.self_id,
          userId = peer,
          time = wire.time,
          subType = wire.sub_type,
          peerId = peer,
        )
      case "bot_offline" =>
        BotOfflineNotice(
          postType = wire.post_type,
          noticeType = wire.notice_type,
          selfId = wire.self_id,
          userId = if (wire.user_id != 0) wire.user_id else wire.self_id,
          time = wire.time,
          subType = wire.sub_type,
          tag = wire.tag.getOrElse(""),
          message = wire.message.getOrElse(""),
        )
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
          case "disband" =>
            GroupDisbandNotice(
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

  private def withGroup(wire: WireNoticeEvent)(build: Long => NoticeEvent): NoticeEvent =
    wire.group_id.map(build).getOrElse(unhandled(wire))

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
