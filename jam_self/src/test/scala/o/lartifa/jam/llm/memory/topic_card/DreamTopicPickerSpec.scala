package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.llm.memory.preference.PreferenceStance
import o.lartifa.jam.llm.memory.preference.PreferenceStance.{Bored, Curious, Dislike, Love}
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class DreamTopicPickerSpec extends AnyFlatSpec with Matchers {

  private def topic(
    id: Long,
    stance: PreferenceStance,
    score: Double,
    heat: Int,
    byKeyword: Boolean = false,
    chat: ChatInfo = ChatInfo(MessageType.GROUP, 1L),
  ): DreamTopicPicker.ScoredTopic =
    DreamTopicPicker.ScoredTopic(
      chat = chat,
      cardId = id,
      title = s"题$id",
      summary = s"摘要$id",
      stance = stance,
      preferenceScore = score,
      byKeyword = byKeyword,
      dayHeat = heat,
    )

  "DreamTopicPicker.select" should "keep only Love and Curious" in {
    val picked = DreamTopicPicker.select(
      Seq(
        topic(1, Love, 0.9, 1),
        topic(2, Curious, 0.8, 1),
        topic(3, Dislike, 0.99, 99),
        topic(4, Bored, 0.99, 99),
      ),
      maxTopics = 10,
    )
    picked.map(_.cardId) shouldBe List(1L, 2L)
  }

  it should "prefer Love over Curious, then keyword, then score, then day heat" in {
    val g1 = ChatInfo(MessageType.GROUP, 1L)
    val g2 = ChatInfo(MessageType.GROUP, 2L)
    val g3 = ChatInfo(MessageType.GROUP, 3L)
    val picked = DreamTopicPicker.select(
      Seq(
        topic(10, Curious, 0.99, 100, chat = g1),
        topic(11, Love, 0.5, 1, chat = g2),
        topic(12, Love, 0.9, 2, byKeyword = true, chat = g3),
        topic(13, Love, 0.9, 50, byKeyword = false, chat = g1),
        topic(14, Love, 0.8, 80, byKeyword = false, chat = g2),
      ),
      maxTopics = 3,
    )
    // Love+keyword first, then Love high score, then Love high heat among remaining
    picked.map(_.cardId) shouldBe List(12L, 13L, 14L)
  }

  it should "merge across groups and cap at maxTopics" in {
    val picked = DreamTopicPicker.select(
      Seq(
        topic(1, Love, 0.9, 10, chat = ChatInfo(MessageType.GROUP, 1L)),
        topic(2, Love, 0.8, 9, chat = ChatInfo(MessageType.GROUP, 2L)),
        topic(3, Curious, 0.9, 100, chat = ChatInfo(MessageType.GROUP, 3L)),
        topic(4, Curious, 0.7, 5, chat = ChatInfo(MessageType.GROUP, 1L)),
      ),
      maxTopics = 3,
    )
    picked.map(_.cardId) shouldBe List(1L, 2L, 3L)
    picked.size shouldBe 3
  }

  it should "return empty when nothing matches" in {
    DreamTopicPicker.select(Seq(topic(1, Bored, 1.0, 9)), maxTopics = 3) shouldBe Nil
  }
}
