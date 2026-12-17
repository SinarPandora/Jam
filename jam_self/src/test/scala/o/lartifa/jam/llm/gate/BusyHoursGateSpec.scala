package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.ChatFallbackService.ImmediateKind
import o.lartifa.jam.onebot.domain.{GroupMessage, PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class BusyHoursGateSpec extends AnyFlatSpec with Matchers {

  private val zone = ActivityCalendarLogic.DefaultZone
  private val settings = GateSettings(wakeActiveWindowMs = 60_000L)

  private def noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String,
    ): Unit = ()
  }

  private def groupMsg(text: String): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = 1L,
      senderId = 10L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 100L,
      sender = SenderInfo(10L),
      outbound = noopOutbound,
    )

  private def privateMsg(text: String): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = "private",
      messageId = 1L,
      senderId = 10L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      sender = SenderInfo(10L),
      outbound = noopOutbound,
    )

  private def msAt(hour: Int, minute: Int): Long =
    LocalDateTime.of(2026, 6, 15, hour, minute).atZone(zone).toInstant.toEpochMilli

  private val busyMode =
    ActivityCalendarLogic.CalendarMode.BusyIn(
      List(ActivityCalendarLogic.TimeRange(9 * 60, 12 * 60)),
    )

  "BusyHoursGate" should "pass private and unset calendar" in {
    val now = msAt(10, 0)
    BusyHoursGate.decidePassive(
      privateMsg("hi"),
      busyMode,
      awake = false,
      now,
    ) shouldBe BusyHoursGate.PassiveOutcome.Pass

    BusyHoursGate.decidePassive(
      groupMsg("hi"),
      ActivityCalendarLogic.CalendarMode.Unset,
      awake = false,
      now,
    ) shouldBe BusyHoursGate.PassiveOutcome.Pass
  }

  it should "skip passive chat when busy and not awake" in {
    val now = msAt(10, 0)
    BusyHoursGate.decidePassive(groupMsg("今天吃啥"), busyMode, awake = false, now) shouldBe a[
      BusyHoursGate.PassiveOutcome.Skip,
    ]
    BusyHoursGate.decidePassive(groupMsg("今天吃啥"), busyMode, awake = true, now) shouldBe
      BusyHoursGate.PassiveOutcome.Pass
  }

  it should "busy-ack without arm; Direct arms; NameOnly skips" in {
    val now = msAt(10, 0)
    val event = groupMsg("你怎么不说话")
    BusyHoursGate.decideImmediate(
      event,
      ImmediateKind.None,
      "你怎么不说话",
      busyMode,
      awake = false,
      settings,
      now,
    ) shouldBe BusyHoursGate.ImmediateOutcome.Ack("我在忙呢")

    BusyHoursGate.shouldArmWake(
      event,
      ImmediateKind.None,
      "你怎么不说话",
      busyMode,
      settings,
      now,
    ) shouldBe false

    BusyHoursGate.shouldArmWake(
      groupMsg("艾尔菲斯回来"),
      ImmediateKind.Direct,
      "艾尔菲斯回来",
      busyMode,
      settings,
      now,
    ) shouldBe true

    BusyHoursGate.decideImmediate(
      groupMsg("艾尔菲斯怎么看"),
      ImmediateKind.NameOnly,
      "艾尔菲斯怎么看",
      busyMode,
      awake = false,
      settings,
      now,
    ) shouldBe a[BusyHoursGate.ImmediateOutcome.Skip]

    BusyHoursGate.shouldArmWake(
      groupMsg("艾尔菲斯怎么看"),
      ImmediateKind.NameOnly,
      "艾尔菲斯怎么看",
      busyMode,
      settings,
      now,
    ) shouldBe false
  }

  it should "pass when calendar says active outside busy ranges" in {
    val now = msAt(15, 0) // outside 09-12 busy
    BusyHoursGate.isChatActive(busyMode, awake = false, now) shouldBe true
    BusyHoursGate.decidePassive(groupMsg("hi"), busyMode, awake = false, now) shouldBe
      BusyHoursGate.PassiveOutcome.Pass
  }
}
