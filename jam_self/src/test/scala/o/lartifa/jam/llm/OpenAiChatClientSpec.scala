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

  it should "explicitly disable thinking for DeepSeek chat calls and enable it for reflect calls" in {
    val cfg = clientCfg.copy(
      baseUrl = "https://api.deepseek.com/v1",
      model = "deepseek-flash",
      thinking = false,
      reflectModel = "deepseek-v4-pro",
      reflectThinking = true,
      reflectReasoningEffort = "high",
    )
    val chatJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 64, webSearch = false, reflect = false),
      ),
    )
    chatJson should include("\"thinking\":{\"type\":\"disabled\"}")
    chatJson should include("\"temperature\":0.5")
    chatJson should include("\"model\":\"deepseek-flash\"")

    val reflectJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", cfg.reflectMaxTokens, webSearch = false, reflect = true),
      ),
    )
    reflectJson should include("\"thinking\":{\"type\":\"enabled\"}")
    reflectJson should include("\"reasoning_effort\":\"high\"")
    reflectJson should include("\"model\":\"deepseek-v4-pro\"")
    reflectJson should include("\"max_tokens\":2048")
    reflectJson should not include "\"temperature\""
  }

  it should "use OpenAI reasoning_effort only on thinking calls for non-DeepSeek endpoints in auto mode" in {
    val cfg = clientCfg.copy(
      baseUrl = "https://proxy.example.com/v1",
      model = "gpt-5-mini",
      thinking = false,
      reflectThinking = true,
      reflectReasoningEffort = "low",
    )
    val chatJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 64, webSearch = false, reflect = false),
      ),
    )
    chatJson should not include "thinking"
    chatJson should not include "reasoning_effort"

    val reflectJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", cfg.reflectMaxTokens, webSearch = false, reflect = true),
      ),
    )
    reflectJson should not include "\"thinking\""
    reflectJson should include("\"reasoning_effort\":\"low\"")
  }

  it should "force reflect endpoint with thinking for deepThink even when images are present" in {
    val cfg = clientCfg.copy(
      baseUrl = "https://api.deepseek.com/v1",
      model = "deepseek-flash",
      thinking = false,
      reflectModel = "deepseek-flash",
      reflectThinking = false,
      reflectReasoningEffort = "high",
      reflectMaxTokens = 2048,
    )
    val json = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(
          cfg,
          "sys",
          "usr",
          cfg.reflectMaxTokens,
          webSearch = false,
          images = List("data:image/png;base64,aaa"),
          deepThink = true,
        ),
      ),
    )
    json should include("\"model\":\"deepseek-flash\"")
    json should include("\"thinking\":{\"type\":\"enabled\"}")
    json should include("\"reasoning_effort\":\"high\"")
    json should include("\"max_tokens\":2048")
    json should include("image_url")
    json should not include "\"temperature\""
  }

  "LlmChatConfig reflect endpoints" should "fall back to main chat endpoint when reflect fields empty" in {
    val cfg = clientCfg.copy(
      baseUrl = "https://api.deepseek.com/v1",
      apiKey = "main-key",
      model = "deepseek-flash",
    )
    cfg.resolvedReflectBaseUrl shouldBe "https://api.deepseek.com/v1"
    cfg.resolvedReflectApiKey shouldBe "main-key"
    cfg.resolvedReflectModel shouldBe "deepseek-flash"

    val custom = cfg.copy(
      reflectBaseUrl = "https://reflect.example.com/v1/",
      reflectApiKey = "reflect-key",
      reflectModel = "deepseek-v4-pro",
    )
    custom.resolvedReflectBaseUrl shouldBe "https://reflect.example.com/v1"
    custom.resolvedReflectApiKey shouldBe "reflect-key"
    custom.resolvedReflectModel shouldBe "deepseek-v4-pro"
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
