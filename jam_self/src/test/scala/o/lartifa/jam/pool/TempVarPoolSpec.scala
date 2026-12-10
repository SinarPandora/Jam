package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.common.util.TimeUtil
import o.lartifa.jam.model.{CommandExecuteContext, VarKey}
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TempVarPoolSpec extends AnyFlatSpec with Matchers {

  private val noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String = "",
    ): Unit = ()
  }



  "TempVarPool" should "support command-scoped vars and mocked VarKey" in {
    val msg = PrivateMessage(
      postType = "message",
      messageType = MessageType.PRIVATE,
      messageId = 1L,
      senderId = 42L,
      selfId = 1L,
      time = 1L,
      message = "hi",
      rawMessage = "hi",
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_FRIEND),
      sender = SenderInfo(42L),
      outbound = noopOutbound,
    )
    implicit val ctx: CommandExecuteContext = null
    val pool = new TempVarPool(msg, TimeUtil.currentTimeStamp)

    TestSupport.runZio(pool.updateOrElseSet("cap", "v1")).`shouldBe`("v1")
    TestSupport.runZio(pool.get("cap")).`shouldBe`(Some("v1"))

    val mocked = VarKey("m", VarKey.Mocked)
    TestSupport.runZio(mocked.updateOrElseSet("x")).`shouldBe`("x")
    TestSupport.runZio(mocked.query).`shouldBe`(Some("x"))
  }
}