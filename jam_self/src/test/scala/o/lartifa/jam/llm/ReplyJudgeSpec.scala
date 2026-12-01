package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyJudgeSpec extends AnyFlatSpec with Matchers {

  "ReplyJudge.parse" should "read 回 and 接 as yes" in {
    ReplyJudge.parse("回") shouldBe Some(true)
    ReplyJudge.parse("接") shouldBe Some(true)
    ReplyJudge.parse("  回吧") shouldBe Some(true)
  }

  it should "prefer 不" in {
    ReplyJudge.parse("不回") shouldBe Some(false)
    ReplyJudge.parse("不接") shouldBe Some(false)
  }

  it should "reject blank or chatter" in {
    ReplyJudge.parse("") shouldBe None
    ReplyJudge.parse("嗯好的") shouldBe None
    ReplyJudge.parse(null) shouldBe None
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

  "ReplyJudge.buildUser" should "mark lull scenes" in {
    val text = ReplyJudge.buildUser(Seq("你：在吗"), "吃了吗", lull = true)
    text should include("静了一会儿")
    text should include("吃了吗")
  }
}
