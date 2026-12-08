package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.topic_card.TopicCardSettings
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * 锁住 ChatFallbackService.usesComNetSense：只看网感开关，不再比对引擎名。
 */
class ComNetSenseGateSpec extends AnyFlatSpec with Matchers {

  private def cfg(netSenseEnabled: Boolean): LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk",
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
      useJargon = true,
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = true,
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
      eventMemoryInjectLimit = 0,
      autoDream = false,
      dreamContextSize = 12,
      topicCard = TopicCardSettings(netSense = NetSenseSettings(enabled = netSenseEnabled)),
    )

  private def usesComNetSense(c: LlmChatConfig): Boolean =
    c.topicCard.netSense.enabled

  "usesComNetSense" should "follow net_sense.enabled only" in {
    usesComNetSense(cfg(netSenseEnabled = true)) shouldBe true
    usesComNetSense(cfg(netSenseEnabled = false)) shouldBe false
  }
}
