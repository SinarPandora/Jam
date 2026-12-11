package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class FocusCoplanSpec extends AnyFlatSpec with Matchers {

  private val group = ChatInfo(MessageType.GROUP, 100L)
  private val priv = ChatInfo(MessageType.PRIVATE, 200L)
  private val members = List(group, priv)

  "FocusCoplan.parsePlan" should "parse JSON actions and drop unknown chats" in {
    val raw =
      """[{"to":"group_100","say":"群里回一句"},{"to":"private_200","say":""},{"to":"group_999","say":"不该有"}]"""
    val actions = FocusCoplan.parsePlan(raw, members, group)
    actions.map(a => a.to.serialize -> a.say) shouldBe List(
      "group_100" -> "群里回一句",
      "private_200" -> "",
    )
  }

  it should "treat bare text as reply to trigger chat" in {
    val actions = FocusCoplan.parsePlan("嗯，我在听", members, priv)
    actions shouldBe List(FocusCoplan.Action(priv, "嗯，我在听"))
  }

  it should "strip code fences and skip silence markers" in {
    val raw =
      """```json
        |[{"to":"group_100","say":"skip"},{"to":"private_200","say":"私聊一下"}]
        |```""".stripMargin
    val actions = FocusCoplan.parsePlan(raw, members, group)
    actions.map(a => a.to.serialize -> a.say) shouldBe List(
      "group_100" -> "",
      "private_200" -> "私聊一下",
    )
  }

  "FocusCoplan.buildPrompt" should "mention member keys and trigger" in {
    val prompt = FocusCoplan.buildPrompt(
      persona = "你是果酱",
      members = members,
      memberContext = "[group_100]\n用户1：嗨",
      trigger = priv,
      triggerText = "在吗",
      triggerSpeaker = "暗黑大局",
      clockHint = "现在是：2026年12月1日 17:03",
    )
    prompt.system should include("group_100")
    prompt.system should include("private_200")
    prompt.system should include("暗黑大局 说：「在吗」")
    prompt.user should include("嗨")
    prompt.user.linesIterator.next() shouldBe "关联会话近况："
    val lines = prompt.user.linesIterator.toList
    val clockIdx = lines.indexWhere(_.contains("现在是：2026年12月1日 17:03"))
    val jsonIdx = lines.indexWhere(_.contains("请输出规划 JSON："))
    clockIdx should be >= 0
    jsonIdx should be > clockIdx
  }

  "FocusCoplan.gatherMemberContext" should "resolve preferred names and expand bot quotes and mentions" in {
    val now = java.time.LocalDateTime.of(2026, 12, 8, 17, 0)
    val botPrev = o.lartifa.jam.database.MessageRecord(
      id = 1L,
      message = "别熬夜啦",
      messageId = 10L,
      senderId = 9L,
      selfId = 9L,
      senderName = "艾尔菲斯",
      timestamp = now,
    )
    val groupRows = Seq(
      o.lartifa.jam.database.MessageRecord(
        id = 2L,
        message = "[CQ:reply,id=10]马上睡了 [CQ:at,qq=22]",
        messageId = 11L,
        senderId = 11L,
        selfId = 9L,
        senderName = "神父今天填坑了吗",
        timestamp = now.plusSeconds(10),
      ),
    )
    val privRows = Seq(
      o.lartifa.jam.database.MessageRecord(
        id = 3L,
        message = "晚安",
        messageId = 12L,
        senderId = 22L,
        selfId = 9L,
        senderName = "Sinar",
        timestamp = now.plusSeconds(20),
      ),
    )
    val ctx = o.lartifa.jam.testing.TestSupport.runZio {
      FocusCoplan.gatherMemberContext(
        members = members,
        perChatLimit = 4,
        botSelfId = 9L,
        preferredNamesLookup = _ => zio.ZIO.succeed(Map(11L -> "习子", 22L -> "喵君")),
        lookupMessageById = id => zio.ZIO.succeed(if (id == 10L) Some(botPrev) else None),
        memberHistoryLookup = (c, _) => zio.ZIO.succeed(if (c == group) groupRows else privRows),
        characterName = () => "艾尔菲斯",
      )
    }
    ctx should include("习子：[引用]你：别熬夜啦马上睡了  @喵君")
    ctx should include("喵君：晚安")
    ctx should not include "神父今天填坑了吗"
    ctx should not include "Sinar"
  }
}
