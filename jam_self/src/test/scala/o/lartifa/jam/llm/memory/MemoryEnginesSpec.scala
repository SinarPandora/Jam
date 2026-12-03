package o.lartifa.jam.llm.memory

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.llm.LlmChatConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MemoryEnginesSpec extends AnyFlatSpec with Matchers {

  "MemoryEngines.normalize" should "map aliases to mai_bot" in {
    MemoryEngines.normalize("") shouldBe MemoryEngines.MaiBot
    MemoryEngines.normalize("mai_bot") shouldBe MemoryEngines.MaiBot
    MemoryEngines.normalize("MaiBot") shouldBe MemoryEngines.MaiBot
    MemoryEngines.normalize("default") shouldBe MemoryEngines.MaiBot
  }

  it should "recognize neuron" in {
    MemoryEngines.normalize("neuron") shouldBe MemoryEngines.Neuron
    MemoryEngines.normalize("NEURON") shouldBe MemoryEngines.Neuron
  }

  it should "recognize topic_card aliases" in {
    MemoryEngines.normalize("topic_card") shouldBe MemoryEngines.TopicCard
    MemoryEngines.normalize("topiccard") shouldBe MemoryEngines.TopicCard
    MemoryEngines.normalize("topic-card") shouldBe MemoryEngines.TopicCard
  }

  "LlmChatConfig.readMemoryEngine" should "default to mai_bot" in {
    LlmChatConfig.readMemoryEngine(ConfigFactory.empty()) shouldBe "mai_bot"
  }

  it should "read memory.engine" in {
    val conf = ConfigFactory.parseString("""memory { engine = "neuron" }""")
    LlmChatConfig.readMemoryEngine(conf) shouldBe "neuron"
  }

  it should "read topic_card engine" in {
    val conf = ConfigFactory.parseString("""memory { engine = "topic_card" }""")
    LlmChatConfig.readMemoryEngine(conf) shouldBe "topic_card"
  }

  "MaiBotMemoryEngine" should "expose dialogueContextSize from config" in {
    val engine = new MaiBotMemoryEngine(cfg = () => stubCfg(contextSize = 42))
    engine.dialogueContextSize shouldBe 42
  }

  private def stubCfg(contextSize: Int): LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = contextSize,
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
      embeddingModel = "",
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
      memoryEngine = "mai_bot",
    )
}
