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
}
