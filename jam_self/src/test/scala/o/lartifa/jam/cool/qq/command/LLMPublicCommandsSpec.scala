package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.PublicCommandResult
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.JamContext
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * 群友可用的 `！ask` 指令边界。
 */
class LLMPublicCommandsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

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

  override def beforeEach(): Unit = MasterCommandShell.clear()
  override def afterEach(): Unit = MasterCommandShell.clear()

  "LLMPublicCommands" should "register ask" in {
    LLMPublicCommands.commands.flatMap(_.names) should contain("ask")
    MasterCommands.publicCommands.flatMap(_.names) should contain("ask")
  }

  it should "reply usage when question is empty" in {
    val cmd = LLMPublicCommands.commands.head
    val result = JamContext.runZIO(cmd.run(groupMsg("！ask"), "ask", Nil))
    result shouldBe PublicCommandResult.ReplyNow("用法：！ask 你的问题")
  }

  "MasterCommandShell with public ask" should "consume empty ask with usage text" in {
    MasterCommandShell.register(
      commands = Nil,
      publicCommands = LLMPublicCommands.commands,
    )
    JamContext.runZIO(MasterCommandShell.handleZIO(groupMsg("！ask"))) match {
      case MasterCommandShell.Consume(immediate, _) =>
        immediate shouldBe "用法：！ask 你的问题"
      case other =>
        fail(s"expected Consume, got $other")
    }
  }

  it should "parse !ask with question args" in {
    MasterCommandShell.parse("！ask 酱香饼是啥", Seq("！", "!")) shouldBe
      Some(MasterCommandShell.ParsedCommand("ask", List("酱香饼是啥")))
    MasterCommandShell.parse("!ask 今天天气如何", Seq("！", "!")) shouldBe
      Some(MasterCommandShell.ParsedCommand("ask", List("今天天气如何")))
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
}
