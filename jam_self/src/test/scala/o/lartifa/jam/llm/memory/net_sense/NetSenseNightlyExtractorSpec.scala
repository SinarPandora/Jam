package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.ChatTopicCardRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class NetSenseNightlyExtractorSpec extends AnyFlatSpec with Matchers {

  private val t0 = LocalDateTime.of(2026, 12, 4, 20, 0)

  private def card(title: String, summary: String): ChatTopicCardRecord =
    ChatTopicCardRecord(
      id = 1L,
      chatType = "group",
      chatId = 1L,
      title = title,
      summary = summary,
      participants = "甲",
      messageCount = 3,
      startedAt = t0,
      lastActiveAt = t0,
      updatedAt = t0,
    )

  "NetSenseNightlyExtractor.extractRules" should "only keep taught lines with usable meanings" in {
    val cards = List(
      card("晚上唠嗑", "绝绝子就是特别好"),
      card("又聊梗", "绝绝子 绝绝子，还有人提 yyds"),
      card("继续", "yyds yyds 又出现了"),
    )
    val drafts = NetSenseNightlyExtractor.extractRules(cards, minRepeat = 2, maxTerms = 8)
    drafts.map(_.term) shouldBe List("绝绝子")
    drafts.head.meaning shouldBe "特别好"
    drafts.forall(d => NetSenseMeaning.isUsable(d.meaning)) shouldBe true
    drafts.forall(_.source == NetSenseSources.NightlyExtract) shouldBe true
  }

  "NetSenseNightlyExtractor.parseDrafts" should "parse json array of terms" in {
    val raw =
      """杂音
        |[{"term":"NSFW","meaning":"不宜工作时打开","aliases":["开车"]},{"term":"yyds","meaning":"永远的神","aliases":[]}]
        |尾巴""".stripMargin
    val drafts = NetSenseNightlyExtractor.parseDrafts(raw, confidence = 2)
    drafts.map(_.term) should contain allOf ("NSFW", "yyds")
    drafts.find(_.term == "NSFW").map(_.aliases) shouldBe Some(List("开车"))
    drafts.forall(_.confidence == 2) shouldBe true
  }
}
