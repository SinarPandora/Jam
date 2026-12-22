package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.{BotPreferenceRecord, ChatTopicCardRecord}
import o.lartifa.jam.llm.memory.preference.PreferenceMatcher.CachedPreference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class TopicCardLoveKeepSpec extends AnyFlatSpec with Matchers {

  private val loveWords = List("酱香饼", "红茶", "看书")

  private def lovePref(topic: String, keywords: List[String] = Nil): CachedPreference =
    CachedPreference(
      record = BotPreferenceRecord(
        id = 1L,
        topic = topic,
        keywords = keywords.mkString(","),
        valence = 80,
        engagement = 50,
        lastTriggeredAt = LocalDateTime.now(),
        updatedAt = LocalDateTime.now(),
      ),
      keywords = if (keywords.isEmpty) List(topic) else keywords,
      embedding = None,
    )

  private def curiousPref(topic: String): CachedPreference =
    CachedPreference(
      record = BotPreferenceRecord(
        id = 2L,
        topic = topic,
        keywords = topic,
        valence = 20,
        engagement = 40,
        lastTriggeredAt = LocalDateTime.now(),
        updatedAt = LocalDateTime.now(),
      ),
      keywords = List(topic),
      embedding = None,
    )

  "TopicCardLoveKeep.loveWordsFrom" should "keep Love words and skip Curious" in {
    val words = TopicCardLoveKeep.loveWordsFrom(Seq(lovePref("酱香饼"), curiousPref("新番")))
    words should contain("酱香饼")
    words should not contain "新番"
  }

  "TopicCardLoveKeep.keepOnFace" should "append a love word that chat mentioned but the card dropped" in {
    val (title, summary) = TopicCardLoveKeep.keepOnFace(
      title = "mayaru长途飞行、机票与旅行计划讨论",
      summary = "大家在聊机票和行程",
      sources = Seq("五月回来记得带酱香饼给我呀"),
      loveWords = loveWords,
    )
    title shouldBe "mayaru长途飞行、机票与旅行计划讨论"
    summary should include("酱香饼")
    summary should include("机票和行程")
  }

  it should "leave the card unchanged when the love word is already on the face" in {
    val (_, summary) = TopicCardLoveKeep.keepOnFace(
      title = "酱香饼",
      summary = "有人要带酱香饼",
      sources = Seq("带酱香饼"),
      loveWords = loveWords,
    )
    summary shouldBe "有人要带酱香饼"
  }

  "TopicCardLoveKeep.keepActions" should "put the love word onto the only card in the batch" in {
    val now = System.currentTimeMillis()
    val batch = List(
      IncomingLine(11L, 1L, "五月", "机票改签了", now),
      IncomingLine(12L, 2L, "甲", "五月回来记得带酱香饼给我呀", now + 1),
    )
    val actions = List(
      TopicCardAction.UpdateCard(
        id = 7L,
        title = "机票与旅行计划",
        summary = "大家在聊机票",
        participants = List("五月", "甲"),
        messageCountDelta = 2,
      ),
    )
    val kept = TopicCardLoveKeep.keepActions(actions, batch, Nil, loveWords)
    kept.head match {
      case u: TopicCardAction.UpdateCard =>
        u.summary should include("酱香饼")
      case other =>
        fail(s"expected update, got $other")
    }
  }

  it should "keep a love word that was already on the old card after a rewrite" in {
    val now = System.currentTimeMillis()
    val old = ChatTopicCardRecord(
      id = 7L,
      chatType = "group",
      chatId = 1L,
      title = "机票",
      summary = "聊到酱香饼",
      participants = "甲",
      messageCount = 3,
      firstMsgId = 1L,
      lastMsgId = 3L,
      startedAt = LocalDateTime.now().minusHours(1),
      lastActiveAt = LocalDateTime.now().minusMinutes(5),
      updatedAt = LocalDateTime.now().minusMinutes(5),
    )
    val batch = List(IncomingLine(13L, 1L, "甲", "那班飞机晚点了", now))
    val actions = List(
      TopicCardAction.UpdateCard(
        id = 7L,
        title = "航班延误",
        summary = "飞机晚点",
        participants = List("甲"),
        messageCountDelta = 1,
      ),
    )
    val kept = TopicCardLoveKeep.keepActions(actions, batch, Seq(old), loveWords)
    kept.head match {
      case u: TopicCardAction.UpdateCard =>
        u.summary should include("酱香饼")
      case other =>
        fail(s"expected update, got $other")
    }
  }

  it should "attach a love word to the speaker's card when the batch splits" in {
    val now = System.currentTimeMillis()
    val batch = List(
      IncomingLine(21L, 1L, "甲", "这把好难", now),
      IncomingLine(22L, 2L, "乙", "晚上想喝红茶", now + 1),
    )
    val actions = List(
      TopicCardAction.CreateCard("游戏", "甲在打游戏", List("甲"), 1),
      TopicCardAction.CreateCard("晚饭", "乙在聊晚饭", List("乙"), 1),
    )
    val kept = TopicCardLoveKeep.keepActions(actions, batch, Nil, loveWords)
    kept.head match {
      case c: TopicCardAction.CreateCard =>
        c.summary should not include "红茶"
      case other => fail(s"expected create, got $other")
    }
    kept(1) match {
      case c: TopicCardAction.CreateCard =>
        c.summary should include("红茶")
      case other => fail(s"expected create, got $other")
    }
  }
}
