package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LLMChatConfigEmbeddingEndpointSpec extends AnyFlatSpec with Matchers {

  private def cfg(
    baseUrl: String = "https://api.deepseek.com/v1",
    apiKey: String = "chat-key",
    embeddingBaseUrl: String = "",
    embeddingApiKey: String = "",
  ): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = baseUrl,
      apiKey = apiKey,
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
      useExpression = false,

      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingBaseUrl = embeddingBaseUrl,
      embeddingApiKey = embeddingApiKey,
      embeddingModel = "bge-m3",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,

      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",







      autoDream = false,
      dreamContextSize = 12,
    )

  "resolvedEmbeddingBaseUrl" should "fall back to chat baseUrl when empty" in {
    cfg().resolvedEmbeddingBaseUrl shouldBe "https://api.deepseek.com/v1"
  }

  it should "use dedicated embedding base and strip trailing slash" in {
    cfg(embeddingBaseUrl = "http://127.0.0.1:11434/v1/")
      .resolvedEmbeddingBaseUrl shouldBe "http://127.0.0.1:11434/v1"
  }

  "resolvedEmbeddingApiKey" should "fall back to chat apiKey when empty" in {
    cfg().resolvedEmbeddingApiKey shouldBe "chat-key"
  }

  it should "keep Ollama placeholder key without falling back" in {
    cfg(embeddingApiKey = "ollama").resolvedEmbeddingApiKey shouldBe "ollama"
  }
}
