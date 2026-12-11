package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OpenAiChatClientSpec extends AnyFlatSpec with Matchers {

  private val client = new OpenAiChatClient(() =>
    LLMChatConfig(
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

      expressionSampleSize = 3,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 6,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,

      visionMaxBytes = 2 * 1024 * 1024,
      visionMaxSide = 2048,
      visionMaxCount = 3,
       visionDetail = "low",







      autoDream = false,
      dreamContextSize = 12,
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

  it should "fail on empty content and mention reasoning_content when thinking filled the budget" in {
    val raw =
      """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":"","reasoning_content":"先想一想……"}}]}"""
    val msg = intercept[IllegalStateException] {
      client.extractContent(raw)
    }.getMessage
    msg should include("message.content")
    msg should include("reasoning_content")
    msg should include("finish_reason=length")
  }

  it should "fail on empty content with finish_reason even without reasoning_content" in {
    val raw =
      """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"   "}}]}"""
    intercept[IllegalStateException] {
      client.extractContent(raw)
    }.getMessage should include("finish_reason=stop")
  }

  "OpenAiChatClient.extractUsage" should "read DeepSeek cache hit/miss fields" in {
    val raw =
      """{"usage":{"prompt_tokens":100,"prompt_cache_hit_tokens":80,"prompt_cache_miss_tokens":20,"completion_tokens":5},"choices":[{"message":{"content":"ok"}}]}"""
    client.extractUsage(raw) shouldBe OpenAiChatClient.Usage(cacheHit = 80, cacheMiss = 20, completion = 5)
  }

  it should "fall back to prompt_tokens_details.cached_tokens" in {
    val raw =
      """{"usage":{"prompt_tokens":50,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":40}},"choices":[{"message":{"content":"ok"}}]}"""
    client.extractUsage(raw) shouldBe OpenAiChatClient.Usage(cacheHit = 40, cacheMiss = 10, completion = 3)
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
      reflectReasoningEffort = "low",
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
    // 例行 reflect 可配 low；deepThink 仍固定 high
    json should include("\"reasoning_effort\":\"high\"")
    json should include("\"max_tokens\":2048")
    json should include("image_url")
    json should not include "\"temperature\""
  }

  it should "keep routine reflect on configured low effort while deepThink and dream stay high" in {
    val cfg = clientCfg.copy(
      baseUrl = "https://api.deepseek.com/v1",
      model = "deepseek-flash",
      reflectThinking = true,
      reflectReasoningEffort = "low",
    )
    val reflectJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 128, webSearch = false, reflect = true),
      ),
    )
    reflectJson should include("\"thinking\":{\"type\":\"enabled\"}")
    reflectJson should include("\"reasoning_effort\":\"low\"")

    val deepJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(cfg, "sys", "usr", 128, webSearch = false, deepThink = true),
      ),
    )
    deepJson should include("\"thinking\":{\"type\":\"enabled\"}")
    deepJson should include("\"reasoning_effort\":\"high\"")

    val dreamJson = org.json4s.jackson.JsonMethods.compact(
      org.json4s.jackson.JsonMethods.render(
        client.buildPayload(
          cfg,
          "sys",
          "usr",
          128,
          webSearch = false,
          reflect = true,
          reasoningEffortOverride = Some("high"),
        ),
      ),
    )
    dreamJson should include("\"thinking\":{\"type\":\"enabled\"}")
    dreamJson should include("\"reasoning_effort\":\"high\"")
  }

  "OpenAiChatClient.buildAttributedPayload" should "interleave per-image speaker text labels right before each image_url" in {
    val payload = client.buildAttributedPayload(
      clientCfg,
      "sys",
      "usr",
      64,
      webSearch = false,
      images = List(
        OpenAiChatClient.LabeledImage("data:image/png;base64,aaa", "【附图#1｜发送人：对】"),
        OpenAiChatClient.LabeledImage("data:image/png;base64,bbb", "【附图#2｜发送人：杯子】"),
      ),
      imageDetail = "low",
    )
    val json = org.json4s.jackson.JsonMethods.compact(org.json4s.jackson.JsonMethods.render(payload))
    val idxUser = json.indexOf("\"text\":\"usr\"")
    val idxLabel1 = json.indexOf("【附图#1｜发送人：对】")
    val idxImg1 = json.indexOf("data:image/png;base64,aaa")
    val idxLabel2 = json.indexOf("【附图#2｜发送人：杯子】")
    val idxImg2 = json.indexOf("data:image/png;base64,bbb")
    idxUser should be >= 0
    idxLabel1 should be > idxUser
    idxImg1 should be > idxLabel1
    idxLabel2 should be > idxImg1
    idxImg2 should be > idxLabel2
  }

  "OpenAiChatClient.completeAttributed" should "delegate to overridden complete in test subclasses" in {
    var capturedImages: List[String] = Nil
    val sub = new OpenAiChatClient(() => clientCfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): zio.Task[String] = {
        capturedImages = images
        zio.ZIO.succeed("ok")
      }
    }
    val out = TestSupport.runZio(
      sub.completeAttributed(
        "sys",
        "usr",
        images = List(OpenAiChatClient.LabeledImage("data:image/png;base64,aaa", "【附图#1｜发送人：对】")),
      ),
    )
    out shouldBe "ok"
    capturedImages shouldBe List("data:image/png;base64,aaa")
  }

  "LLMChatConfig reflect endpoints" should "fall back to main chat endpoint when reflect fields empty" in {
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

  private def clientCfg: LLMChatConfig =
    LLMChatConfig(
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

      expressionSampleSize = 3,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 6,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,

      visionMaxBytes = 2 * 1024 * 1024,
      visionMaxSide = 2048,
      visionMaxCount = 3,
       visionDetail = "low",







      autoDream = false,
      dreamContextSize = 12,
    )
}
