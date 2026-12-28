package o.lartifa.jam.onebot.protocol

import o.lartifa.jam.onebot.domain.{GroupMessage, PrivateMessage}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.onebot.protocol.event.MessageEventCodec
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * 入站消息 Schema 解码。
 *
 * Author: sinar
 * 2026/11/27
 */
class MessageEventCodecSpec extends AnyFlatSpec with Matchers {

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

  private val groupFixture =
    """{
      |  "post_type": "message",
      |  "message_type": "group",
      |  "sub_type": "normal",
      |  "message_id": 424242,
      |  "group_id": 713201079,
      |  "user_id": 10002,
      |  "self_id": 90001,
      |  "font": 0,
      |  "time": 1700000000,
      |  "message": "验证券",
      |  "raw_message": "验证券",
      |  "sender": {
      |    "user_id": 10002,
      |    "nickname": "验证用户",
      |    "card": "",
      |    "role": "member"
      |  }
      |}""".stripMargin

  "MessageEventCodec" should "decode verify-jam group fixture" in {
    val msg = MessageEventCodec.tryDecode(groupFixture, noopOutbound)
    msg.isDefined.`shouldBe`(true)
    val group = msg.get.asInstanceOf[GroupMessage]
    group.groupId.`shouldBe`(713201079L)
    group.senderId.`shouldBe`(10002L)
    group.message.`shouldBe`("验证券")
    group.sender.nickname.`shouldBe`(Some("验证用户"))
  }

  it should "decode private message and CQ escapes" in {
    val raw =
      """{"post_type":"message","message_type":"private","message_id":1,"user_id":2,"self_id":3,"time":4,"message":"a&#91;b&#93;","raw_message":"a[b]","sub_type":"friend"}"""
    val msg = MessageEventCodec.tryDecode(raw, noopOutbound).get
    msg shouldBe a[PrivateMessage]
    msg.message.`shouldBe`("a[b]")
    msg.rawMessage.`shouldBe`("a[b]")
  }

  private def decodeGroup(message: String, rawMessage: Option[String]): GroupMessage = {
    val rawField = rawMessage.fold("")(raw => s""""raw_message":"$raw",""")
    MessageEventCodec.tryDecode(
      s"""{"post_type":"message","message_type":"group","message_id":1,"group_id":7,"user_id":2,"self_id":3,"time":4,$rawField"message":"$message"}""",
      noopOutbound,
    ).get.asInstanceOf[GroupMessage]
  }

  it should "drop the name LLBot adds to at, in both message and raw_message" in {
    val wire = "[CQ:reply,id=5][CQ:at,qq=123,name=真葱] 在吗 [CQ:at,qq=1234,name=杯子]"
    val clean = "[CQ:reply,id=5][CQ:at,qq=123] 在吗 [CQ:at,qq=1234]"
    val both = decodeGroup(wire, Some(wire))
    both.message shouldBe clean
    both.rawMessage shouldBe clean

    val messageOnly = decodeGroup(wire, None)
    messageOnly.message shouldBe clean
    messageOnly.rawMessage shouldBe clean
  }

  it should "drop at names holding escaped commas, brackets and a fake at" in {
    val wire =
      "[CQ:at,qq=123,name=a&#44;qq=9&#93;&#91;CQ:at&#44;qq=9&#93;&amp;$1=\\n] 在吗"
    val msg = decodeGroup(wire, Some(wire))
    msg.message shouldBe "[CQ:at,qq=123] 在吗"
    msg.rawMessage shouldBe "[CQ:at,qq=123] 在吗"
    decodeGroup("[CQ:at,name=真葱,qq=123]", None).message shouldBe "[CQ:at,qq=123]"
    decodeGroup("[CQ:at,qq=123,name=]", None).message shouldBe "[CQ:at,qq=123]"
  }

  it should "keep at-all, plain at and typed text unchanged" in {
    decodeGroup("[CQ:at,qq=all] 开会", None).message shouldBe "[CQ:at,qq=all] 开会"
    decodeGroup("[CQ:at,qq=123] 在吗", None).message shouldBe "[CQ:at,qq=123] 在吗"
    decodeGroup("&#91;CQ:at,qq=1,name=x&#93; subType=1", None).message shouldBe "[CQ:at,qq=1,name=x] subType=1"
    decodeGroup("[CQ:contact,type=qq,id=1,name=x]", None).message shouldBe "[CQ:contact,type=qq,id=1,name=x]"
  }

  it should "rename LLBot image subType to sub_type and leave NapCat images alone" in {
    val wire = "[CQ:image,file=a.png,subType=1,url=https://x/a?p=1&amp;subType=2,file_size=9]"
    val msg = decodeGroup(wire, Some(wire))
    msg.message shouldBe "[CQ:image,file=a.png,sub_type=1,url=https://x/a?p=1&subType=2,file_size=9]"
    msg.rawMessage shouldBe "[CQ:image,file=a.png,sub_type=1,url=https://x/a?p=1&amp;subType=2,file_size=9]"

    decodeGroup("[CQ:image,summary=&#91;动画表情&#93;,file=a.png,sub_type=1,url=https://x/a]", None).message shouldBe
      "[CQ:image,summary=[动画表情],file=a.png,sub_type=1,url=https://x/a]"
  }

  it should "drop discuss messages NapCat does not send" in {
    MessageEventCodec.tryDecode(
      """{"post_type":"message","message_type":"discuss","message_id":1,"user_id":2,"self_id":3,"time":4,"message":"hi","discuss_id":9}""",
      noopOutbound,
    ).isEmpty.`shouldBe`(true)
  }

  it should "ignore non-message post_type" in {
    MessageEventCodec.tryDecode(
      """{"post_type":"notice","notice_type":"poke","message_type":"group","message_id":1,"user_id":2,"self_id":3,"time":4,"message":"x"}""",
      noopOutbound,
    ).isEmpty.`shouldBe`(true)
  }
}
