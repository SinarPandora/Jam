package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OpenAiChatClientSpec extends AnyFlatSpec with Matchers {

  private val client = new OpenAiChatClient(() =>
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = true,
      useJargon = true,
      expressionSampleSize = 3,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 6,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = true,
      visionMaxBytes = 2 * 1024 * 1024,
      visionMaxSide = 2048,
      visionMaxCount = 3,
       visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
       personMemoryBatchMs = 180000,
      autoEventMemory = false,
      eventMemoryBatchSize = 8,
      eventMemoryBatchMs = 300000,
       eventMemoryInjectLimit = 4,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "mai_bot",
    ),
  )

  "OpenAiChatClient.extractContent" should "read choices[0].message.content" in {
    val raw =
      """{"choices":[{"message":{"role":"assistant","content":"  嗯嗯，吃了  "}}]}"""
    client.extractContent(raw) shouldBe "嗯嗯，吃了"
  }

  it should "fail when choices missing" in {
    intercept[IllegalStateException] {
      client.extractContent("""{"error":"nope"}""")
    }.getMessage should include("choices")
  }

  "OpenAiChatClient.buildPayload" should "omit search tools when webSearch is false" in {
    val cfg = clientCfg
    val json = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 64, webSearch = false),
      ),
    )
    json should not include "deepseek_web_search"
    json should not include "safety_check"
  }

  it should "declare DeepSeek web tools and safety_check when webSearch is true" in {
    val cfg = clientCfg
    val json = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 64, webSearch = true),
      ),
    )
    json should include("deepseek_web_search")
    json should include("deepseek_read_url")
    json should include("safety_check")
  }

  it should "emit image_url content parts when images are provided" in {
    val cfg = clientCfg
    val json = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(
          cfg,
          "sys",
          "usr",
          64,
          webSearch = false,
          images = List("data:image/png;base64,aaa"),
          imageDetail = "low",
        ),
      ),
    )
    json should include("image_url")
    json should include("data:image/png;base64,aaa")
    json should include("\"detail\":\"low\"")
  }

  private def clientCfg: LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = true,
      useJargon = true,
      expressionSampleSize = 3,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 6,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = true,
      visionMaxBytes = 2 * 1024 * 1024,
      visionMaxSide = 2048,
      visionMaxCount = 3,
       visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
       personMemoryBatchMs = 180000,
      autoEventMemory = false,
      eventMemoryBatchSize = 8,
      eventMemoryBatchMs = 300000,
       eventMemoryInjectLimit = 4,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "mai_bot",
    )
}
