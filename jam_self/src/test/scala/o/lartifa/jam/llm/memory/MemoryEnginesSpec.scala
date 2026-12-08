package o.lartifa.jam.llm.memory

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.topic_card.TopicCardMemoryEngine
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MemoryEnginesSpec extends AnyFlatSpec with Matchers {

  "LlmChatConfig.readLegacyEngineName" should "ignore empty and topic_card aliases" in {
    LlmChatConfig.readLegacyEngineName(ConfigFactory.empty()) shouldBe None
    LlmChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "topic_card" }"""),
    ) shouldBe None
    LlmChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "topic-card" }"""),
    ) shouldBe None
  }

  it should "surface retired engine names for warning" in {
    LlmChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "mai_bot" }"""),
    ) shouldBe Some("mai_bot")
    LlmChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "neuron" }"""),
    ) shouldBe Some("neuron")
    LlmChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "weird" }"""),
    ) shouldBe Some("weird")
  }

  "MemoryEngines.current" should "always return TopicCardMemoryEngine" in {
    val cfg = stubCfg()
    MemoryEngines.current(() => cfg) shouldBe theSameInstanceAs(TopicCardMemoryEngine.shared)
  }

  private def stubCfg(): LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 12,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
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
      embeddingModel = "emb",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = false,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
      personMemoryBatchMs = 0,
      autoEventMemory = false,
      eventMemoryBatchSize = 8,
      eventMemoryBatchMs = 0,
      eventMemoryInjectLimit = 4,
      autoDream = false,
      dreamContextSize = 12,
    )
}
