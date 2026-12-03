package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.database.BotPreferenceRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class PreferenceMatcherSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 3, 12, 0)

  private def rec(id: Long, topic: String, keywords: String): BotPreferenceRecord =
    BotPreferenceRecord(
      id = id,
      topic = topic,
      topicKey = PreferenceTopicKey.of(topic),
      keywords = keywords,
      valence = 40,
      engagement = 50,
      reason = "",
      origin = PreferenceOrigins.Learned,
      status = PreferenceOrigins.StatusActive,
      lastTriggeredAt = now,
      updatedAt = now,
    )

  "PreferenceMatcher" should "prefer keyword hits without needing vectors" in {
    val cache = List(
      PreferenceMatcher.CachedPreference(rec(1, "披萨", "披萨"), List("披萨"), None),
      PreferenceMatcher.CachedPreference(rec(2, "炒股", "炒股"), List("炒股"), None),
    )
    val hits = PreferenceMatcher.matchText("今晚有人点披萨吗", cache, limit = 2)
    hits.map(_.record.topic) shouldBe List("披萨")
    hits.head.byKeyword shouldBe true
  }

  it should "fall back to cosine when keywords miss" in {
    val embA = Array(1.0f, 0.0f, 0.0f)
    val embB = Array(0.0f, 1.0f, 0.0f)
    val cache = List(
      PreferenceMatcher.CachedPreference(rec(1, "红茶", "红茶"), List("红茶"), Some(embA)),
      PreferenceMatcher.CachedPreference(rec(2, "炒股", "炒股"), List("炒股"), Some(embB)),
    )
    val hits =
      PreferenceMatcher.matchText(
        "来点暖暖的",
        cache,
        topicEmbedding = Some(Array(0.9f, 0.1f, 0.0f)),
        minSemanticScore = 0.5,
        limit = 1,
      )
    hits.map(_.record.topic) shouldBe List("红茶")
    hits.head.byKeyword shouldBe false
  }
}
