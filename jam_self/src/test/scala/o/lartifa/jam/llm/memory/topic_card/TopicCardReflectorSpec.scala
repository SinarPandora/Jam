package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class TopicCardReflectorSpec extends AnyFlatSpec with Matchers {

  private def card(id: Long, title: String = "旧话题"): ChatTopicCardRecord =
    ChatTopicCardRecord(
      id = id,
      chatType = "group",
      chatId = 1L,
      title = title,
      summary = "旧摘要",
      participants = "甲",
      messageCount = 3,
      firstMsgId = 1L,
      lastMsgId = 3L,
      startedAt = LocalDateTime.now().minusHours(1),
      lastActiveAt = LocalDateTime.now().minusMinutes(5),
      updatedAt = LocalDateTime.now().minusMinutes(5),
    )

  "TopicCardReflector.parseActions" should "parse multi-topic JSON and strip fences and thinking" in {
    val raw =
      """<think>先分析两个话题</think>
        |```json
        |[
        |  {"op":"update","id":7,"title":"绝区零","summary":"大家在聊新图","participants":["甲","乙"],"message_count":2},
        |  {"op":"create","title":"拔电源","summary":"在开玩笑","participants":["丙"],"message_count":1}
        |]
        |```""".stripMargin
    val actions = TopicCardReflector.parseActions(raw, Set(7L))
    actions.size shouldBe 2
    actions.head shouldBe a[TopicCardAction.UpdateCard]
    actions(1) shouldBe a[TopicCardAction.CreateCard]
  }

  it should "downgrade update with unknown id to create" in {
    val raw =
      """[{"op":"update","id":99,"title":"新事","summary":"内容","participants":["甲"],"message_count":1}]"""
    val actions = TopicCardReflector.parseActions(raw, Set(1L))
    actions.head shouldBe a[TopicCardAction.CreateCard]
  }

  "TopicCardReflector.parseActionsStrict" should "distinguish explicit empty array from malformed output" in {
    TopicCardReflector.parseActionsStrict("[]", Set.empty) shouldBe Some(Nil)
    TopicCardReflector.parseActionsStrict("<think>全是水话</think>\n[]", Set.empty) shouldBe Some(Nil)
    TopicCardReflector.parseActionsStrict("不是合法JSON", Set.empty) shouldBe None
    TopicCardReflector.parseActionsStrict("", Set.empty) shouldBe None
    TopicCardReflector.parseActionsStrict("""[{"op":"create"}]""", Set.empty) shouldBe None
  }

  "TopicCardReflector.fallbackAction" should "append to recent open card" in {
    val batch = List(IncomingLine(10, 1, "甲", "绝区零新活动来了", System.currentTimeMillis()))
    val open = Seq(card(7L, "绝区零"))
    val action = TopicCardReflector.fallbackAction(batch, open, System.currentTimeMillis())
    action.get shouldBe a[TopicCardAction.UpdateCard]
  }

  it should "create when no recent card" in {
    val batch = List(IncomingLine(10, 1, "甲", "新话题来了", System.currentTimeMillis()))
    val action = TopicCardReflector.fallbackAction(batch, Nil, System.currentTimeMillis())
    action.get shouldBe a[TopicCardAction.CreateCard]
  }

  "TopicCardReflector.buildPrompt" should "label bot lines as 你(机器人) and instruct not putting 你 in participants" in {
    val now = System.currentTimeMillis()
    val batch = List(
      IncomingLine(10L, 42L, "习子", "我今天早点睡", now),
      IncomingLine(10L, 9L, "你", "好呀，晚安", now + 1000L, isBot = true),
    )
    val prompt = TopicCardReflector.buildPrompt(batch, Nil)
    prompt.system should include("你(机器人)")
    prompt.system should include("不要写「你」")
    prompt.user should include("习子：我今天早点睡")
    prompt.user should include("你(机器人)：好呀，晚安")
    prompt.system should include("具体食物名、作品名要留在标题或摘要里")
  }
}
