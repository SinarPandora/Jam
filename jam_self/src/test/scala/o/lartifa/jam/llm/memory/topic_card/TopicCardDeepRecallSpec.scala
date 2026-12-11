package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class TopicCardDeepRecallSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 11, 20, 0)

  private def card(id: Long, title: String, hoursAgo: Int): ChatTopicCardRecord =
    ChatTopicCardRecord(
      id = id,
      chatType = "group",
      chatId = 1L,
      title = title,
      summary = s"$title 摘要",
      participants = "马雅茹",
      messageCount = 3,
      firstMsgId = id,
      lastMsgId = id,
      startedAt = now.minusHours(hoursAgo.toLong + 1),
      lastActiveAt = now.minusHours(hoursAgo.toLong),
      updatedAt = now.minusHours(hoursAgo.toLong),
    )

  "TopicCardDeepRecall" should "放过高相关旧卡并按相似度截断" in {
    val near = Seq(card(1, "刚才聊天气", 1))
    val candidates = Seq(
      card(1, "刚才聊天气", 1) -> 0.90,
      card(72, "mushroom 是马雅茹的猫", 200) -> 0.61,
      card(99, "无关旧话题", 180) -> 0.40,
      card(362, "mushroom 铲屎日常", 190) -> 0.55,
    )
    val deep = TopicCardDeepRecall.select(candidates, near, minScore = 0.52, maxCards = 2)
    deep.map(_.id) shouldBe List(72L, 362L)
  }

  it should "在阈值关闭或低相关时不穿透" in {
    val near = Seq(card(1, "近景", 1))
    val candidates = Seq(card(2, "旧话", 100) -> 0.40)
    TopicCardDeepRecall.select(candidates, near, minScore = 0.52, maxCards = 2) shouldBe empty
    TopicCardDeepRecall.select(candidates, near, minScore = 0.0, maxCards = 2) shouldBe empty
    TopicCardDeepRecall.select(Seq(card(2, "旧话", 100) -> 0.90), near, minScore = 0.52, maxCards = 0) shouldBe empty
  }
}
