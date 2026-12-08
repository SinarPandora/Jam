package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class NearIdleCutSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 8, 17, 0)
  private val selfId = 10001L

  private def card(id: Long, title: String, hoursAgo: Long): ChatTopicCardRecord =
    ChatTopicCardRecord(
      id = id,
      chatType = "private",
      chatId = 2L,
      title = title,
      summary = s"$title 摘要",
      participants = "甲",
      messageCount = 2,
      firstMsgId = id,
      lastMsgId = id,
      startedAt = now.minusHours(hoursAgo + 1),
      lastActiveAt = now.minusHours(hoursAgo),
      updatedAt = now.minusHours(hoursAgo),
    )

  private def msg(
    id: Long,
    senderId: Long,
    hoursAgo: Long,
    text: String = "hi",
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = id,
      senderId = senderId,
      selfId = selfId,
      timestamp = now.minusHours(hoursAgo),
    )

  "NearIdleCut.keepCards" should "drop cards older than near_idle_hours" in {
    val kept = NearIdleCut.keepCards(
      Seq(card(1, "旧", 48), card(2, "近", 2)),
      now,
      nearIdleHours = 24,
    )
    kept.map(_.title) shouldBe Seq("近")
  }

  it should "no-op when near_idle_hours is 0" in {
    val cards = Seq(card(1, "旧", 72))
    NearIdleCut.keepCards(cards, now, nearIdleHours = 0) shouldBe cards
  }

  "NearIdleCut.keepMessages" should "clear window when last human message is past threshold" in {
    val hist = Seq(
      msg(3, selfId, 1, "bot late"),
      msg(2, 20002L, 30, "human old"),
    )
    NearIdleCut.keepMessages(hist, selfId, now, nearIdleHours = 24) shouldBe empty
  }

  it should "keep messages inside the idle window" in {
    val hist = Seq(
      msg(4, 20002L, 1, "human recent"),
      msg(3, selfId, 2, "bot"),
      msg(2, 20002L, 5, "human earlier"),
      msg(1, 20002L, 40, "human stale"),
    )
    val kept = NearIdleCut.keepMessages(hist, selfId, now, nearIdleHours = 24)
    kept.map(_.messageId) shouldBe Seq(4L, 3L, 2L)
  }

  it should "no-op when near_idle_hours is 0" in {
    val hist = Seq(msg(1, 20002L, 100))
    NearIdleCut.keepMessages(hist, selfId, now, nearIdleHours = 0) shouldBe hist
  }
}
