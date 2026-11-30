package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class FocusGroupsSpec extends AnyFlatSpec with Matchers {

  "FocusGroups.peersOf" should "return sibling chats in the same focus group" in {
    val groups = List(
      List("group_100", "private_200", "group_100"),
      List("group_9", "private_8"),
    )
    val peers = FocusGroups.peersOf(ChatInfo(MessageType.GROUP, 100L), groups)
    peers.map(_.serialize).toSet shouldBe Set("private_200")
  }

  it should "return empty when chat not in any group" in {
    FocusGroups.peersOf(ChatInfo(MessageType.PRIVATE, 1L), List(List("group_2", "private_3"))) shouldBe Nil
  }

  "FocusGroups.membersOf" should "include self" in {
    val groups = List(List("group_100", "private_200"))
    val members = FocusGroups.membersOf(ChatInfo(MessageType.GROUP, 100L), groups)
    members.map(_.serialize).toSet shouldBe Set("group_100", "private_200")
  }

  "FocusGroups.scopeKey" should "be stable regardless of member order" in {
    val a = List(ChatInfo(MessageType.GROUP, 1L), ChatInfo(MessageType.PRIVATE, 2L))
    val b = List(ChatInfo(MessageType.PRIVATE, 2L), ChatInfo(MessageType.GROUP, 1L))
    FocusGroups.scopeKey(a) shouldBe FocusGroups.scopeKey(b)
    FocusGroups.scopeKey(a) should startWith("focus:")
  }
}
