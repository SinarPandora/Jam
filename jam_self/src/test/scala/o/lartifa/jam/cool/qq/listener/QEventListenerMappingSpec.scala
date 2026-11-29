package o.lartifa.jam.cool.qq.listener

import o.lartifa.jam.cool.qq.listener.event.*
import o.lartifa.jam.onebot.domain.*
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * #44：冷路径 notice → SSDL 事件名（不构造会读 BotConfig 的 MemberDec）。
 */
@RunWith(classOf[JUnitRunner])
class QEventListenerMappingSpec extends AnyFlatSpec with Matchers {

  "QEventListener.toCqEvent" should "map kick and kick_me to distinct SSDL names" in {
    QEventListener.toCqEvent(
      GroupMemberKickNotice("notice", "group_decrease", 9L, 2L, 10L, Some("kick"), 1L, 3L)
    ).get shouldBe a[MemberKickEvent]
    QEventListener.toCqEvent(
      SelfKickedNotice("notice", "group_decrease", 9L, 9L, 10L, Some("kick_me"), 1L, 3L)
    ).get shouldBe a[SelfBeKickEvent]
  }

  it should "map recall and upload" in {
    QEventListener.toCqEvent(FriendRecallNotice("notice", "friend_recall", 9L, 2L, 10L, None, 11L)).get shouldBe a[PrivateRecallEvent]
    QEventListener.toCqEvent(GroupRecallNotice("notice", "group_recall", 9L, 2L, 10L, None, 1L, 3L, 11L)).get shouldBe a[GroupRecallEvent]
    QEventListener.toCqEvent(GroupFileUploadNotice("notice", "group_upload", 9L, 2L, 10L, None, 1L, "f1", "a.jpg", 12L)).get shouldBe a[GroupFileUploadEvent]
  }

  it should "map NapCat surface notices to SSDL names" in {
    QEventListener.toCqEvent(GroupDisbandNotice("notice", "group_decrease", 9L, 2L, 10L, Some("disband"), 1L, 3L)).get.name shouldBe "群解散"
    QEventListener.toCqEvent(GroupAdminNotice("notice", "group_admin", 9L, 9L, 10L, Some("set"), 1L)).get.name shouldBe "被设为管理员"
    QEventListener.toCqEvent(GroupAdminNotice("notice", "group_admin", 9L, 2L, 10L, Some("unset"), 1L)).get.name shouldBe "被取消管理员"
    QEventListener.toCqEvent(GroupBanNotice("notice", "group_ban", 9L, 9L, 10L, Some("ban"), 1L, 3L, 60L)).get.name shouldBe "被禁言"
    QEventListener.toCqEvent(GroupBanNotice("notice", "group_ban", 9L, 2L, 10L, Some("lift_ban"), 1L, 3L, 0L)).get.name shouldBe "被解除禁言"
    QEventListener.toCqEvent(GroupCardNotice("notice", "group_card", 9L, 2L, 10L, None, 1L, "新", "旧")).get.name shouldBe "群名片变更"
    QEventListener.toCqEvent(GroupEssenceNotice("notice", "essence", 9L, 4L, 10L, Some("add"), 1L, 3L, 4L, 8L)).get.name shouldBe "精华消息"
    QEventListener.toCqEvent(GroupEssenceNotice("notice", "essence", 9L, 4L, 10L, Some("delete"), 1L, 3L, 4L, 8L)).get.name shouldBe "取消精华"
    QEventListener.toCqEvent(GroupTitleNotice("notice", "notify", 9L, 2L, 10L, Some("title"), 1L, "龙")).get.name shouldBe "头衔变更"
    QEventListener.toCqEvent(FriendAddNotice("notice", "friend_add", 9L, 2L, 10L, None)).get.name shouldBe "好友添加"
    QEventListener.toCqEvent(BotOfflineNotice("notice", "bot_offline", 9L, 9L, 10L, None, "kick", "掉线")).get.name shouldBe "机器人离线"
  }

  "QEventListener.ignoreSelfNotice" should "let notices aimed at the bot through" in {
    QEventListener.ignoreSelfNotice(
      SelfKickedNotice("notice", "group_decrease", 9L, 9L, 10L, Some("kick_me"), 1L, 3L)
    ) shouldBe false
    QEventListener.ignoreSelfNotice(
      GroupBanNotice("notice", "group_ban", 9L, 9L, 10L, Some("ban"), 1L, 3L, 60L)
    ) shouldBe false
  }
}
