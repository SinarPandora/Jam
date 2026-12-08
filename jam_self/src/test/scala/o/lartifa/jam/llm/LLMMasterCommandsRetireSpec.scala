package o.lartifa.jam.llm

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.cool.qq.command.LLMMasterCommands
import o.lartifa.jam.llm.memory.net_sense.NetSenseSettings
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Runtime, Task, Unsafe}

/** 退役旧笔记 / 旧黑话命令后的主人入口回归。 */
class LLMMasterCommandsRetireSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrow()
    }

  private val outbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = 2L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String = "",
    ): Unit = ()
  }

  private def groupMsg(text: String): GroupMessage = GroupMessage(
    postType = "message",
    messageType = "group",
    messageId = 2L,
    senderId = 10001L,
    selfId = 9L,
    time = 1L,
    message = text,
    rawMessage = text,
    font = 0L,
    subType = None,
    groupId = 123L,
    sender = SenderInfo(10001L),
    outbound = outbound,
  )

  "LLMMasterCommands 记黑话" should "refuse when net-sense is disabled" in {
    val base = LLMChatConfig.fromRoot(ConfigFactory.empty(), jamConfigPath = "")
    val off = base.copy(
      topicCard = base.topicCard.copy(netSense = NetSenseSettings(enabled = false)),
    )
    LLMChatConfig.installConfigForTest(off)
    try {
      val cmd = LLMMasterCommands.commands
        .find(_.names.map(_.toLowerCase).contains("记黑话"))
        .getOrElse(fail("missing 记黑话"))
      run(cmd.task(groupMsg("!记黑话 词 义"), "记黑话", List("词", "义"))) shouldBe
        "网感词条未开启，现在记不了"
    } finally LLMChatConfig.clearConfigForTest()
  }
}
