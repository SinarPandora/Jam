package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyJudge.Verdict
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyJudgeSpec extends AnyFlatSpec with Matchers {

  "ReplyJudge.parse" should "read 回 and 接 as short" in {
    ReplyJudge.parse("回") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("接") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("  回吧") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("可以回") shouldBe Some(Verdict.Short)
  }

  it should "prefer 不回 over 回 anywhere in the text" in {
    ReplyJudge.parse("不回") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("不接") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("还是不回吧") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("不想") shouldBe Some(Verdict.Skip)
  }

  it should "read 想 and 认真 as deep" in {
    ReplyJudge.parse("想") shouldBe Some(Verdict.Deep)
    ReplyJudge.parse("认真") shouldBe Some(Verdict.Deep)
    ReplyJudge.parse("还是想一下") shouldBe Some(Verdict.Deep)
  }

  it should "reject blank or chatter" in {
    ReplyJudge.parse("") shouldBe None
    ReplyJudge.parse("嗯好的") shouldBe None
    ReplyJudge.parse(null) shouldBe None
  }

  "ReplyJudge.silenceLine" should "tell a fresh chat from a recent reply" in {
    ReplyJudge.silenceLine(3, everSpoke = false) shouldBe "你这轮还没开口。"
    ReplyJudge.silenceLine(1, everSpoke = true) shouldBe "你刚说过话。"
    ReplyJudge.silenceLine(4, everSpoke = true) should include("4")
  }

  "ReplyJudge.buildUser" should "mark lull scenes" in {
    val text = ReplyJudge.buildUser(
      Seq("你：在吗"),
      "吃了吗",
      lull = true,
      "你刚说过话。",
      speaker = "喵君",
      clockHint = "现在是：2026年12月1日 17:03",
    )
    text should include("静了一会儿")
    text should include("喵君：吃了吗")
    text should include("你刚说过话。")
    text should include("谁：说了什么")
    text should include("不回、回 或 想")
    text.linesIterator.next() shouldBe "现在是：2026年12月1日 17:03"
  }

  it should "label a burst as one turn with the speaker" in {
    val text = ReplyJudge.buildUser(Seq("甲：早"), "上一句\n下一句", lull = false, speaker = "暗黑大局")
    text should include("暗黑大局 连着说：上一句\n下一句")
  }

  "ReplyJudge.asideLine" should "only warn when the last reply was to someone else and still fresh" in {
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) should include(
      "旁白就别接",
    )
    ReplyJudge.asideLine(1L, 1L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 100_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(0L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 0L) shouldBe ""
  }

  "ChatFallbackService.tokenBudget" should "raise rich and search ceilings" in {
    val c = LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 4,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 120,
      maxTokensRich = 320,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = false,
      useJargon = false,
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.3,
      autoLearnJargon = false,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 1,
      personMemoryBatchMs = 0,
      autoEventMemory = false,
      eventMemoryBatchSize = 1,
      eventMemoryBatchMs = 0,
      eventMemoryInjectLimit = 0,
      autoDream = false,
      dreamContextSize = 2,
      memoryEngine = "mai_bot",
    )
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = false) shouldBe 120
    ChatFallbackService.tokenBudget(c, rich = true, webSearch = false) shouldBe 320
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = true) shouldBe 320
  }

  "ReplyJudge.burstLine" should "warn when recent window already has 3+ collapsed bot turns" in {
    val now = java.time.LocalDateTime.now()
    def botRow(id: Long, secAgo: Long, msg: String) =
      o.lartifa.jam.database.MessageRecord(
        id = id,
        message = msg,
        messageId = id,
        messageType = "group",
        postType = "message",
        senderId = 90001L,
        selfId = 90001L,
        timestamp = now.minusSeconds(secAgo),
      )
    val twoTurns = Seq(botRow(2, 10, "b"), botRow(1, 90, "a"))
    ReplyJudge.burstLine(twoTurns, 90001L) shouldBe ""
    val threeTurns = Seq(botRow(3, 10, "c"), botRow(2, 90, "b"), botRow(1, 170, "a"))
    ReplyJudge.burstLine(threeTurns, 90001L) should include("连插了好几轮")
  }

  "ReplyJudge.parseLines" should "parse line-by-line and JSON multi-line verdicts and fall back safely" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
    val ids = List("L1", "L2", "L3", "L4")
    val parsed = ReplyJudge.parseLines(
      """L1: 点一下
        |- L2: 深追(想)
        |L3：深追
        |L4: 不回""".stripMargin,
      ids,
    )
    parsed shouldBe Map(
      "L1" -> LineAction.Light,
      "L2" -> LineAction.Deep(think = true),
      "L3" -> LineAction.Deep(think = false),
      "L4" -> LineAction.Skip,
    )

    val fromJson = ReplyJudge.parseLines(
      """{"lines":[{"id":"L1","action":"深追","think":true},{"id":"L2","action":"点一下"},{"id":"L3","action":"不回"}]}""",
      List("L1", "L2", "L3"),
    )
    fromJson shouldBe Map(
      "L1" -> LineAction.Deep(think = true),
      "L2" -> LineAction.Light,
      "L3" -> LineAction.Skip,
    )

    // 单线旧格式单字兼容
    ReplyJudge.parseLines("想", List("L1")) shouldBe Map("L1" -> LineAction.Deep(think = true))
    ReplyJudge.parseLines("回", List("L1")) shouldBe Map("L1" -> LineAction.Deep(think = false))
    ReplyJudge.parseLines("不回", List("L1")) shouldBe Map("L1" -> LineAction.Skip)

    // 多线时乱码返回空映射（由调用方当全不回）
    ReplyJudge.parseLines("嗯嗯好的", List("L1", "L2")) shouldBe Map.empty
  }
}
