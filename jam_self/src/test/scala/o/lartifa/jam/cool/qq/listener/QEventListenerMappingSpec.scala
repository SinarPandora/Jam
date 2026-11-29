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

  "QEventListener.ignoreSelfNotice" should "never drop kick_me" in {
    QEventListener.ignoreSelfNotice(
      SelfKickedNotice("notice", "group_decrease", 9L, 9L, 10L, Some("kick_me"), 1L, 3L)
    ) shouldBe false
  }
}
