package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OpenAiEmbeddingClientSpec extends AnyFlatSpec with Matchers {

  private val client = new OpenAiEmbeddingClient(() =>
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
      embeddingModel = "text-embedding-3-small",
      useVectorExpression = true,
      useVectorEmoji = true,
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

  "OpenAiEmbeddingClient.extractEmbedding" should "read data[0].embedding" in {
    val raw = """{"data":[{"embedding":[0.1,0.25,-0.5],"index":0}]}"""
    client.extractEmbedding(raw) shouldBe Array(0.1f, 0.25f, -0.5f)
  }

  it should "fail when data missing" in {
    intercept[IllegalStateException] {
      client.extractEmbedding("""{"error":"nope"}""")
    }.getMessage should include("data")
  }

  "PgVectorLiteral" should "format floats for pgvector" in {
    PgVectorLiteral.fromFloats(Array(0.1f, 0.2f)) should startWith("[")
    PgVectorLiteral.fromFloats(Array(0.1f, 0.2f)) should endWith("]")
    PgVectorLiteral.fromFloats(Array(0.1f, 0.2f)) should include("0.10000000")
  }
}
