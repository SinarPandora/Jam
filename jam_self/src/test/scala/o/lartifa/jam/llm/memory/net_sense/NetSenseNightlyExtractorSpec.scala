package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord}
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

  private def msg(id: Long, sender: Long, name: String, text: String, postType: String = "message"): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = if (postType == "placeholder") -1L else id,
      messageType = "group",
      postType = postType,
      rawMessage = text,
      selfId = 100L,
      senderId = sender,
      groupId = 1L,
      senderName = name,
      timestamp = t0.plusMinutes(id),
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

  "NetSenseNightlyExtractor.extractRulesFromMessages" should "keep taught lines and skip placeholders" in {
    val msgs = List(
      msg(1L, 7L, "甲", "草就是好笑的意思"),
      msg(2L, 100L, "bot", "草就是占位", postType = "placeholder"),
      msg(3L, 8L, "乙", "今天下雨了"),
    )
    val drafts = NetSenseNightlyExtractor.extractRulesFromMessages(msgs)
    drafts.map(_.term) shouldBe List("草")
    drafts.head.meaning shouldBe "好笑的意思"
  }

  "NetSenseNightlyExtractor.parseDraftsStrict" should "parse rich json array with usage_hint and related_terms" in {
    val raw =
      """```json
        |[
        |  {
        |    "term": "极速暗器",
        |    "meaning": "九姐姐打计算器 jisuanqi 拆成 ji su an qi 打出的错字梗",
        |    "aliases": [],
        |    "usage_hint": "笔误时用，例如：在内部火影通道使用极速暗器",
        |    "related_terms": ["内部火影通道", "计算器"]
        |  }
        |]
        |```""".stripMargin
    val parsed = NetSenseNightlyExtractor.parseDraftsStrict(raw, confidence = 3, NetSenseSources.TaughtByUser)
    val drafts = parsed.get
    drafts should have size 1
    drafts.head.term shouldBe "极速暗器"
    drafts.head.meaning should include("ji su an qi")
    drafts.head.usageHint should include("内部火影通道")
    drafts.head.relatedTerms shouldBe List("内部火影通道", "计算器")
    drafts.head.source shouldBe NetSenseSources.TaughtByUser
    drafts.head.confidence shouldBe 3
  }

  it should "distinguish explicit empty array from invalid output" in {
    NetSenseNightlyExtractor.parseDraftsStrict("[]", confidence = 3) shouldBe Some(Nil)
    NetSenseNightlyExtractor.parseDraftsStrict("这不是 JSON", confidence = 3) shouldBe None
  }

  "NetSenseNightlyExtractor.buildFastPrompt" should "include neighbor lines before current text" in {
    val prompt = NetSenseNightlyExtractor.buildFastPrompt(
      "喵君",
      Seq("先说背景：九姐姐打字老手滑"),
      "极速暗器这个梗就是 jisuanqi 打错了",
    )
    prompt.user should include("喵君：先说背景：九姐姐打字老手滑")
    prompt.user should include("喵君：极速暗器这个梗就是 jisuanqi 打错了")
  }
}
