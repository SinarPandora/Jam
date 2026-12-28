package o.lartifa.jam.onebot.protocol.api

import o.lartifa.jam.onebot.OneBotHttpClient
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * BotApi JSON 解析冒烟（不启真实 HTTP；用假 client 直接喂 body 不现实，
 * 这里测清单模型 + 通过反射不到的路径改测 Stub 形状约定）。
 *
 * Author: sinar
 * 2026/11/28
 */
class HttpBotApiJsonSpec extends AnyFlatSpec with Matchers {

  "BotApi domain models" should "hold query fields used by jam_self" in {
    val m = GroupMemberInfo(1L, "n", card = "c", unfriendly = true, age = 18)
    m.card shouldBe "c"
    m.unfriendly shouldBe true
    StrangerInfo(2L, "s", age = 3).age shouldBe 3
    GroupInfo(9L, "g").groupName shouldBe "g"
    FriendInfo(4L, "f").userId shouldBe 4L
    GroupSummary(5L, "gg").groupId shouldBe 5L
  }

  it should "expose Groovy ReturnData + JavaBean shape for group member list" in {
    val m = GroupMemberInfo(752250218L, "nick", card = "护甲")
    m.getUserId shouldBe 752250218L
    m.getCard shouldBe "护甲"
    m.getNickname shouldBe "nick"
    m.displayName shouldBe "护甲"
    GroupMemberInfo(1L, "n", card = "  ").displayName shouldBe "n"

    val ret = QueryList(List(m), status = "ok")
    ret.getStatus shouldBe "ok"
    ret.data should have size 1
    ret.getData shouldBe a[java.util.List[?]]
    ret.getData.get(0).getCard shouldBe "护甲"
  }

  it should "construct HttpBotApi over a client" in {
    val client = new OneBotHttpClient("127.0.0.1", 9)
    val api: BotApi = new HttpBotApi(client)
    api should not be null
  }

  it should "parse NapCat get_msg data (raw_message + nested sender)" in {
    val body =
      """{"status":"ok","retcode":0,"data":{"time":1700000000,"message_type":"group","message_id":42,"real_id":42,"user_id":10001,"group_id":713201079,"raw_message":"hi","message":"hi","sender":{"user_id":10001,"nickname":"喵"}}}"""
    val msg = BotApiJson.parseObj(body).map(BotApiJson.storedMessageFrom).get
    msg.messageId shouldBe 42L
    msg.userId shouldBe 10001L
    msg.groupId shouldBe 713201079L
    msg.rawMessage shouldBe "hi"
    msg.nickname shouldBe "喵"
    msg.getRawMessage shouldBe "hi"
  }

  it should "normalize LLBot at and image params from get_msg" in {
    val body =
      """{"data":{"message_id":1,"raw_message":"[CQ:at,qq=9,name=果酱][CQ:image,file=a.png,subType=1,url=https://x/a]","sender":{}}}"""
    BotApiJson.parseObj(body).map(BotApiJson.storedMessageFrom).get.rawMessage shouldBe
      "[CQ:at,qq=9][CQ:image,file=a.png,sub_type=1,url=https://x/a]"
  }

  it should "fall back to CQ array text when raw_message is empty" in {
    val body =
      """{"data":{"message_id":1,"message":[{"type":"text","data":{"text":"甲"}},{"type":"text","data":{"text":"乙"}}],"sender":{}}}"""
    BotApiJson.parseObj(body).map(BotApiJson.storedMessageFrom).get.rawMessage shouldBe "甲乙"
  }

  it should "parse NapCat get_forward_msg messages with raw_message" in {
    val body =
      """{"status":"ok","retcode":0,"data":{"messages":[{"sender":{"user_id":10001,"nickname":"喵"},"raw_message":"你好","time":1},{"sender":{"user_id":10002,"card":"乙"},"message":[{"type":"text","data":{"text":"世界"}}]}]}}"""
    val nodes = BotApiJson.parseForwardNodes(body)
    nodes should have size 2
    nodes.head.userId shouldBe 10001L
    nodes.head.nickname shouldBe "喵"
    nodes.head.text shouldBe "你好"
    nodes(1).nickname shouldBe "乙"
    nodes(1).text shouldBe "世界"
  }

  it should "parse get_forward_msg content segment array" in {
    val body =
      """{"data":{"messages":[{"user_id":9,"nickname":"丙","content":[{"type":"text","data":{"text":"段"}}]}]}}"""
    val nodes = BotApiJson.parseForwardNodes(body)
    nodes.head.text shouldBe "段"
    nodes.head.userId shouldBe 9L
  }

  it should "parse NapCat _get_group_notice list" in {
    val body =
      """{"data":[{"notice_id":"n1","sender_id":9,"publish_time":2,"message":{"text":"公告","image":[],"images":[]}}]}"""
    val notices = BotApiJson.parseArr(body).map(BotApiJson.groupNoticeFrom)
    notices should have size 1
    notices.head.noticeId shouldBe "n1"
    notices.head.text shouldBe "公告"
    notices.head.getSenderId shouldBe 9L
  }

  it should "parse can_send yes and get_status flags" in {
    BotApiJson.parseObj("""{"data":{"yes":true}}""").exists(BotApiJson.boolOf(_, "yes")) shouldBe true
    val st = BotApiJson.parseObj("""{"data":{"online":true,"good":false}}""").get
    BotApiJson.boolOf(st, "online") shouldBe true
    BotApiJson.boolOf(st, "good") shouldBe false
  }
}
