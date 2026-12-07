package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class InterjectionWindowSpec extends AnyFlatSpec with Matchers {

  private val noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  private def groupMsg(msgId: Long, senderId: Long, text: String): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = msgId,
      senderId = senderId,
      selfId = 90001L,
      time = 1000L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 1001L,
      sender = SenderInfo(senderId),
      outbound = noopOutbound,
    )

  private def pending(msgId: Long, senderId: Long, senderName: String, text: String, ts: Long) =
    InterjectionWindow.PendingEntry(msgId, senderId, senderName, text, text, ts, groupMsg(msgId, senderId, text))

  "InterjectionWindow.computeDelayMs" should "return 0 when debounceMs and burstMs are 0" in {
    val snap = InterjectionWindow.WindowSnapshot(
      pending = Vector(pending(1L, 11L, "甲", "hi", 1000L)),
      firstPendingAtMs = 1000L,
      lastMessageAtMs = 1000L,
      lastEvaluatedMsgId = 0L,
    )
    InterjectionWindow.computeDelayMs(
      snap = snap,
      isContinuingSameSender = false,
      burstMs = 0L,
      burstContinueMs = 0L,
      debounceMs = 0L,
      maxWaitMs = 4500L,
      maxPendingMsgs = 5,
      nowMs = 1000L,
    ) shouldBe 0L
  }

  it should "cap wait at maxWaitMs from firstPendingAtMs and return 0 when maxPendingMsgs reached" in {
    val snap2 = InterjectionWindow.WindowSnapshot(
      pending = Vector(pending(1L, 11L, "甲", "a", 1000L), pending(2L, 22L, "乙", "b", 4800L)),
      firstPendingAtMs = 1000L,
      lastMessageAtMs = 4800L,
      lastEvaluatedMsgId = 0L,
    )
    InterjectionWindow.computeDelayMs(
      snap = snap2,
      isContinuingSameSender = false,
      burstMs = 1800L,
      burstContinueMs = 1800L,
      debounceMs = 1200L,
      maxWaitMs = 4500L,
      maxPendingMsgs = 5,
      nowMs = 4800L,
    ) shouldBe 700L

    val snap5 = InterjectionWindow.WindowSnapshot(
      pending = (1 to 5).map(i => pending(i.toLong, i.toLong, s"U$i", "x", 1000L + i * 100L)).toVector,
      firstPendingAtMs = 1000L,
      lastMessageAtMs = 1500L,
      lastEvaluatedMsgId = 0L,
    )
    InterjectionWindow.computeDelayMs(
      snap = snap5,
      isContinuingSameSender = false,
      burstMs = 1800L,
      burstContinueMs = 1800L,
      debounceMs = 1200L,
      maxWaitMs = 4500L,
      maxPendingMsgs = 5,
      nowMs = 1500L,
    ) shouldBe 0L
  }

  it should "keep earlier senders in pending queue and advance handled watermark cleanly" in {
    val win = new InterjectionWindow()
    val (same1, snap1) = win.recordPending("group:1001", pending(101L, 11L, "甲", "今天吃啥", 1000L))
    same1 shouldBe false
    snap1.pending.map(_.messageId) shouldBe Vector(101L)

    val (same2, snap2) = win.recordPending("group:1001", pending(102L, 22L, "乙", "我也饿了", 1400L))
    same2 shouldBe false
    snap2.pending.map(_.messageId) shouldBe Vector(101L, 102L)

    val (same3, snap3) = win.recordPending("group:1001", pending(103L, 22L, "乙", "去吃面吧", 1800L))
    same3 shouldBe true
    snap3.pending.map(_.messageId) shouldBe Vector(101L, 102L, 103L)

    win.markHandledUpTo("group:1001", 101L, 1000L)
    val after1 = win.snapshot("group:1001")
    after1.pending.map(_.messageId) shouldBe Vector(102L, 103L)
    after1.lastEvaluatedMsgId shouldBe 101L

    win.markHandledUpTo("group:1001", 103L, 1800L)
    win.snapshot("group:1001").pending shouldBe Vector.empty
  }
}
