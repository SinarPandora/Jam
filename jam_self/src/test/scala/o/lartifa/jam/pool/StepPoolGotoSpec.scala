package o.lartifa.jam.pool

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.sql.Timestamp
import scala.concurrent.ExecutionContext

/**
 * #43：StepPool.gotoFuture 缺失步骤边界（不触发 JamContext / DB）。
 */
@RunWith(classOf[JUnitRunner])
class StepPoolGotoSpec extends AnyFlatSpec with Matchers {
  private implicit val ec: ExecutionContext = ExecutionContext.global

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

  private def privateMsg(text: String): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = "private",
      messageId = 1L,
      senderId = 10001L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = Some("friend"),
      sender = SenderInfo(userId = 10001L, nickname = Some("t"), sex = None, age = None),
      outbound = noopOutbound,
    )

  "StepPool.gotoFuture" should "fail when step is missing" in {
    val pool = new StepPool(Map.empty, Map.empty)
    implicit val ctx: CommandExecuteContext =
      CommandExecuteContext(
        privateMsg("x"),
        null,
        null,
        pool,
        ec,
        new Timestamp(0L),
      )
    an[ExecutionException] should be thrownBy pool.gotoFuture(999L)
  }
}
