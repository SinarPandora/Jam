package o.lartifa.jam.onebot.protocol

import o.lartifa.jam.onebot.domain.*
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.onebot.protocol.event.{EventDeduper, MetaEventCodec, NoticeEventCodec, RequestEventCodec}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * notice / request Schema 解码与去重。
 *
 * Author: sinar
 * 2026/11/28
 */
class NoticeRequestCodecSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  private val noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def sendDiscuss(discussId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String = "",
    ): Unit = ()
  }

  override def afterEach(): Unit = EventDeduper.clear()

  "NoticeEventCodec" should "decode group poke" in {
    val raw =
      """{"post_type":"notice","notice_type":"notify","sub_type":"poke","group_id":1,"user_id":2,"target_id":3,"self_id":9,"time":10}"""
    val evt = NoticeEventCodec.tryDecode(raw).get
    evt shouldBe a[GroupPokeNotice]
    evt.asInstanceOf[GroupPokeNotice].groupId.`shouldBe`(1L)
  }

  it should "decode friend poke without group_id" in {
    val raw =
      """{"post_type":"notice","notice_type":"notify","sub_type":"poke","user_id":2,"target_id":3,"self_id":9,"time":10}"""
    NoticeEventCodec.tryDecode(raw).get shouldBe a[FriendPokeNotice]
  }

  it should "decode group_recall" in {
    val raw =
      """{"post_type":"notice","notice_type":"group_recall","group_id":1,"user_id":2,"operator_id":3,"self_id":9,"time":10,"message_id":11}"""
    val evt = NoticeEventCodec.tryDecode(raw).get.asInstanceOf[GroupRecallNotice]
    evt.groupId.`shouldBe`(1L)
    evt.messageId.`shouldBe`(11L)
    evt.operatorId.`shouldBe`(3L)
  }

  it should "decode friend_recall" in {
    val raw =
      """{"post_type":"notice","notice_type":"friend_recall","user_id":2,"self_id":9,"time":10,"message_id":11}"""
    NoticeEventCodec.tryDecode(raw).get shouldBe a[FriendRecallNotice]
  }

  it should "decode group_upload file object" in {
    val raw =
      """{"post_type":"notice","notice_type":"group_upload","group_id":1,"user_id":2,"self_id":9,"time":10,"file":{"id":"f1","name":"a.jpg","size":12,"busid":102}}"""
    val evt = NoticeEventCodec.tryDecode(raw).get.asInstanceOf[GroupFileUploadNotice]
    evt.fileName.`shouldBe`("a.jpg")
    evt.fileId.`shouldBe`("f1")
    evt.fileSize.`shouldBe`(12L)
  }

  it should "split group_decrease kick vs leave vs kick_me" in {
    def dec(sub: String) =
      s"""{"post_type":"notice","notice_type":"group_decrease","sub_type":"$sub","group_id":1,"user_id":2,"operator_id":3,"self_id":9,"time":10}"""
    NoticeEventCodec.tryDecode(dec("leave")).get shouldBe a[GroupMemberDecreaseNotice]
    NoticeEventCodec.tryDecode(dec("disband")).get shouldBe a[GroupDisbandNotice]
    NoticeEventCodec.tryDecode(dec("kick")).get shouldBe a[GroupMemberKickNotice]
    val me = NoticeEventCodec.tryDecode(dec("kick_me").replace("\"user_id\":2", "\"user_id\":9")).get
    me shouldBe a[SelfKickedNotice]
  }

  it should "leave honor notify unhandled (NapCat does not push it)" in {
    val raw =
      """{"post_type":"notice","notice_type":"notify","sub_type":"honor","group_id":1,"user_id":2,"self_id":9,"time":10,"honor_type":"talkative"}"""
    NoticeEventCodec.tryDecode(raw).get shouldBe a[UnhandledNotice]
  }

  it should "decode NapCat surface notices" in {
    def note(body: String) =
      NoticeEventCodec.tryDecode(s"""{"post_type":"notice","self_id":9,"time":10,$body}""").get
    note(""""notice_type":"group_admin","sub_type":"set","group_id":1,"user_id":2""") shouldBe a[GroupAdminNotice]
    note(""""notice_type":"group_ban","sub_type":"ban","group_id":1,"user_id":2,"operator_id":3,"duration":60""")
      .asInstanceOf[GroupBanNotice].duration.`shouldBe`(60L)
    note(""""notice_type":"group_card","group_id":1,"user_id":2,"card_new":"新","card_old":"旧"""")
      .asInstanceOf[GroupCardNotice].cardNew.`shouldBe`("新")
    note(""""notice_type":"essence","sub_type":"delete","group_id":1,"user_id":2,"sender_id":4,"operator_id":3,"message_id":8""") shouldBe a[GroupEssenceNotice]
    note(""""notice_type":"notify","sub_type":"title","group_id":1,"user_id":2,"title":"龙"""")
      .asInstanceOf[GroupTitleNotice].title.`shouldBe`("龙")
    note(""""notice_type":"notify","sub_type":"group_name","group_id":1,"user_id":2,"name_new":"新群"""") shouldBe a[GroupNameNotice]
    note(""""notice_type":"friend_add","user_id":2""") shouldBe a[FriendAddNotice]
    note(""""notice_type":"notify","sub_type":"profile_like","operator_id":2,"operator_nick":"喵","times":3""")
      .asInstanceOf[ProfileLikeNotice].times.`shouldBe`(3L)
    note(""""notice_type":"group_msg_emoji_like","group_id":1,"user_id":9,"message_id":8,"is_add":false,"likes":[{"emoji_id":"1","count":2}]""")
      .asInstanceOf[GroupEmojiLikeNotice].added.`shouldBe`(false)
    note(""""notice_type":"notify","sub_type":"input_status","user_id":2,"status_text":"对方正在输入..."""") shouldBe a[InputStatusNotice]
    note(""""notice_type":"notify","sub_type":"gray_tip","group_id":1,"user_id":2,"message_id":8,"content":"{}"""") shouldBe a[GrayTipNotice]
    note(""""notice_type":"online_file_send","sub_type":"receive","peer_id":2""") shouldBe a[OnlineFileNotice]
    note(""""notice_type":"bot_offline","user_id":9,"tag":"kick","message":"掉线"""") shouldBe a[BotOfflineNotice]
    note(""""notice_type":"notify","sub_type":"lucky_king","group_id":1,"user_id":2""") shouldBe a[UnhandledNotice]
  }

  "MetaEventCodec" should "decode heartbeat" in {
    val raw =
      """{"post_type":"meta_event","meta_event_type":"heartbeat","self_id":9,"time":10,"interval":5000}"""
    val evt = MetaEventCodec.tryDecode(raw).get
    evt shouldBe a[MetaHeartbeat]
    evt.asInstanceOf[MetaHeartbeat].interval.`shouldBe`(Some(5000L))
  }

  it should "decode lifecycle" in {
    val raw =
      """{"post_type":"meta_event","meta_event_type":"lifecycle","sub_type":"enable","self_id":9,"time":10}"""
    MetaEventCodec.tryDecode(raw).get shouldBe a[MetaLifecycle]
  }

  it should "reject non-meta post_type" in {
    MetaEventCodec
      .tryDecode("""{"post_type":"notice","meta_event_type":"heartbeat","self_id":9,"time":10}""")
      .isEmpty
      .`shouldBe`(true)
  }

  "RequestEventCodec" should "decode friend request" in {
    val raw =
      """{"post_type":"request","request_type":"friend","flag":"f1","user_id":2,"self_id":9,"time":10,"comment":"hi"}"""
    val evt = RequestEventCodec.tryDecode(raw, noopOutbound).get
    evt shouldBe a[FriendAddRequest]
    evt.flag.`shouldBe`("f1")
  }

  it should "decode group invite only" in {
    val invite =
      """{"post_type":"request","request_type":"group","sub_type":"invite","flag":"g1","group_id":7,"user_id":2,"self_id":9,"time":10}"""
    RequestEventCodec.tryDecode(invite, noopOutbound).get shouldBe a[GroupInviteRequest]
    val add =
      """{"post_type":"request","request_type":"group","sub_type":"add","flag":"g2","group_id":7,"user_id":2,"self_id":9,"time":10}"""
    RequestEventCodec.tryDecode(add, noopOutbound).isEmpty.`shouldBe`(true)
  }

  "EventDeduper" should "drop duplicates within 2s when enabled" in {
    EventDeduper.isNew("group_poke", "1", "k", 100L, enabled = true).`shouldBe`(true)
    EventDeduper.isNew("group_poke", "1", "k", 101L, enabled = true).`shouldBe`(false)
    EventDeduper.isNew("group_poke", "1", "k", 110L, enabled = true).`shouldBe`(true)
    EventDeduper.isNew("group_poke", "1", "k", 110L, enabled = false).`shouldBe`(true)
  }
}
