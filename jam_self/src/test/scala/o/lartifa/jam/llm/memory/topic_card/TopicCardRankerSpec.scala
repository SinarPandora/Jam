package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class TopicCardRankerSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 2, 15, 0)
  private val settings = TopicCardSettings(
    recallTopK = 2,
    minSemanticScore = 0.3,
    semanticWeight = 0.7,
    recencyWeight = 0.3,
    recencyHalfLifeHours = 12.0,
  )

  private def card(id: Long, title: String, hoursAgo: Long): ChatTopicCardRecord =
    ChatTopicCardRecord(
      id = id,
      chatType = "group",
      chatId = 1L,
      title = title,
      summary = s"$title 摘要",
      participants = "甲、乙",
      messageCount = 4,
      firstMsgId = 1L,
      lastMsgId = 4L,
      startedAt = now.minusHours(hoursAgo + 1),
      lastActiveAt = now.minusHours(hoursAgo),
      updatedAt = now.minusHours(hoursAgo),
    )

  "TopicCardRanker.rank" should "prefer recent related topics over older slightly higher scores" in {
    val ranked = TopicCardRanker.rank(
      Seq(
        card(1, "旧话题", 48) -> 0.90,
        card(2, "近话题", 1) -> 0.80,
      ),
      now,
      settings,
    )
    ranked.head.card.title shouldBe "近话题"
  }

  it should "filter below minSemanticScore" in {
    val ranked = TopicCardRanker.rank(
      Seq(card(1, "弱相关", 1) -> 0.1),
      now,
      settings,
    )
    ranked shouldBe empty
  }

  "TopicCardRanker.formatCardsForPrompt" should "respect max chars" in {
    val text = TopicCardRanker.formatCardsForPrompt(
      Seq(card(1, "绝区零", 1), card(2, "拔电源", 1)),
      now,
      maxChars = 40,
    )
    text.length should be <= 40
    text should include("绝区零")
  }
}
