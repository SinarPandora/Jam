package o.lartifa.jam.llm

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Paths}

class LLMChatConfigSpec extends AnyFlatSpec with Matchers {

  "LLMChatConfig.fromRoot" should "parse shipped jam_config.conf across all 8 blocks" in {
    val confPath = Seq(
      "jam_self/conf/ssdl/config/jam_config.conf",
      "conf/ssdl/config/jam_config.conf",
    ).map(p => Paths.get(p).toAbsolutePath).find(Files.isRegularFile(_))
    confPath shouldBe defined

    val root = ConfigFactory.parseFile(confPath.get.toFile).resolve()
    val cfg = LLMChatConfig.fromRoot(root, confPath.get.toString)

    cfg.enabled shouldBe false
    cfg.baseUrl shouldBe "https://api.deepseek.com/v1"
    cfg.model shouldBe "deepseek-flash"
    cfg.thinking shouldBe false
    cfg.thinkingParamStyle shouldBe LLMChatConfig.ThinkingStyleAuto
    cfg.contextSize shouldBe 20
    cfg.maxTokens shouldBe 120
    cfg.maxTokensRich shouldBe 320
    cfg.persona should include("机器人")
    cfg.personaFactsText should include("酱香饼")
    cfg.personaFactsTopK shouldBe 2
    cfg.personaFactsMinScore shouldBe 0.55 +- 0.001
    cfg.personaFactsInlineMaxChars shouldBe 1200
    cfg.topicCard.contextSize shouldBe 20
    cfg.topicCard.nearIdleHours shouldBe 24
    cfg.replyJudgePrompt should include("接话")
    cfg.replyRulesPrompt should include("静默背景")
    cfg.replyInterruptMode shouldBe LLMChatConfig.ReplyInterruptImmediateOnly
    cfg.visionMaxBytes shouldBe 4 * 1024 * 1024
    cfg.visionDownloadMaxBytes shouldBe 20 * 1024 * 1024
    cfg.visionMozJpegPath shouldBe ""
    cfg.visionDetail shouldBe "low"
    cfg.replyGate.cooldownMs shouldBe 8000L
    cfg.replyGate.maxRepliesPerMin shouldBe 4
    cfg.replyGate.topicShiftQuietMessages shouldBe 2
    cfg.replyGate.topicShiftQuietMs shouldBe 15_000L
    cfg.replyGate.nameShutMuteMs shouldBe 600_000L
    cfg.replyGate.nameShutMuteAck shouldBe "好"
    cfg.replyGate.nameShutMutePhrases should contain("闭嘴")
    cfg.replyFrequency shouldBe 100
    cfg.autoDream shouldBe true
    cfg.dreamDayBoundaryHour shouldBe 2
    cfg.dreamDayBoundaryZone shouldBe "Asia/Shanghai"
    cfg.dreamMaxTopics shouldBe 3
    cfg.dreamPrompt should include("第一人称短梦")
    cfg.reflectThinking shouldBe true
    cfg.reflectReasoningEffort shouldBe "high"
    cfg.reflectMaxTokens shouldBe 4096
    cfg.reflectTimeoutMs shouldBe 90000
    cfg.maxChars shouldBe 60
    cfg.maxCharsRich shouldBe 160
    cfg.thinkCooldownMs shouldBe 120_000L
    cfg.lullMs shouldBe 180_000L
    cfg.waitForThink shouldBe true
    cfg.splitReplyInTwo shouldBe true
    cfg.softJunkGuard shouldBe true
    cfg.focusGroups shouldBe Nil
  }

  it should "read custom values from all nested blocks" in {
    val hocon =
      """llm_chat {
        |  enabled = true
        |  chat {
        |    base_url = "https://example.com/v1/"
        |    api_key = "sk-chat"
        |    model = "chat-model"
        |    thinking = true
        |    thinking_param_style = "openai"
        |    temperature = 0.6
        |    timeout_ms = 15000
        |    max_tokens = 200
        |    max_tokens_rich = 500
        |    max_chars = 45
        |    max_chars_rich = 220
        |    persona = "测试人设"
        |    context_size = 20
        |  }
        |  reply {
        |    judge = "测试裁判"
        |    rules = "测试规矩"
        |    burst_ms = 500
        |    attention_ms = 30000
        |    lull_ms = 60000
        |    think_cooldown_ms = 45000
        |    wait_for_think = false
        |    split_in_two = false
        |    soft_junk_guard = false
        |    typing_chars_per_sec = 20
        |    typing_max_ms = 1500
        |    interrupt_mode = "newer_approved"
        |    immediate_on_private = false
        |    immediate_on_at = false
        |    debounce_ms = 800
        |    short_immediate_wait_ms = 400
        |    immediate_on_quote_bot = false
        |    interjection_budget_enabled = false
        |    interjection_debounce_ms = 900
        |    interjection_max_wait_ms = 3000
        |    interjection_max_pending_msgs = 7
        |    judge_max_lines = 3
        |    max_deep_lines = 1
        |    max_light_lines = 1
        |    light_reply_max_chars = 24
        |    quote_reply_when_interleaved = false
        |    response_frequency = 45
        |  }
        |  style {
        |    use_expression = false
        |    expression_sample_size = 5
        |    append_emoji = true
        |    use_vector_expression = true
        |    use_vector_emoji = true
        |    vector_min_score = 0.72
        |  }
        |  vision {
        |    max_bytes = 2097152
        |    max_side = 1024
        |    max_count = 2
        |    detail = "high"
        |    download_max_bytes = 10485760
        |    mozjpeg_path = "/opt/homebrew/opt/mozjpeg/bin/cjpeg"
        |  }
        |  memory {
        |    topic_card {
        |      context_size = 14
        |      batch_size = 5
        |      batch_idle_ms = 12000
        |      recall_top_k = 4
        |      min_semantic_score = 0.4
        |      freshest_cluster_slack_minutes = 2
        |      near_idle_hours = 36
        |      max_prompt_chars = 900
        |      recap_max_prompt_chars = 2000
        |      recap_max_tokens = 400
        |      recap_max_chars = 500
        |      gate {
        cooldown_ms = 9000
        max_replies_per_min = 5
        topic_shift_quiet_messages = 2
        topic_shift_quiet_ms = 30000
        name_shut_mute_ms = 120000
        name_shut_mute_ack = "嗯"
        name_shut_mute_phrases = ["闭嘴", "别说了"]
      }
        |      social {
        |        enabled = true
        |        max_prompt_chars = 420
        |        max_mentioned_people = 2
        |        max_relations = 4
        |        relation_min_evidence = 3
        |        max_familiarity_step = 6
        |        max_affinity_step = 9
        |        suppress_ttl_days = 21
        |        impression_idle_days = 5
        |        preference_idle_days = 14
        |        address_idle_days = 60
        |        relation_idle_days = 20
        |        strong_relation_idle_days = 75
        |        max_facts_per_bucket = 6
        |        max_aliases_per_person = 5
        |      }
        |      preference {
        |        enabled = true
        |        max_learned = 24
        |        max_valence_step = 8
        |        max_engagement_step = 7
        |        min_semantic_score = 0.6
        |        decay_idle_days = 14
        |        suppress_ttl_days = 45
        |        max_prompt_chars = 160
        |      }
        |      net_sense {
        |        enabled = true
        |        max_prompt_terms = 5
        |        max_prompt_chars = 400
        |        nightly_message_limit = 80
        |        fast_reflect_enabled = false
        |        fast_neighbor_limit = 2
        |        fast_neighbor_window_ms = 60000
        |        fast_reflect_signals = ["科普一下"]
        |        stale_idle_days = 45
        |        stale_max_confidence = 3
        |      }
        |    }
        |    dream {
        |      enabled = false
        |      context_size = 16
        |      day_boundary_hour = 3
        |      day_boundary_zone = "Asia/Tokyo"
        |      max_topics = 2
        |      prompt = "做梦"
        |    }
        |  }
        |  reflect {
        |    base_url = "https://reflect.example.com/v1/"
        |    api_key = "sk-reflect"
        |    model = "reflect-model"
        |    thinking = false
        |    reasoning_effort = "high"
        |    max_tokens = 4096
        |    timeout_ms = 90000
        |  }
        |  embedding {
        |    base_url = "http://127.0.0.1:11434/v1/"
        |    api_key = "ollama"
        |    model = "bge-m3"
        |  }
        |  focus {
        |    groups = [["group_1", "private_2"]]
        |    context_size = 9
        |    coplan = true
        |  }
        |}""".stripMargin

    val cfg = LLMChatConfig.fromRoot(ConfigFactory.parseString(hocon), "/tmp/jam_config.conf")

    cfg.enabled shouldBe true
    cfg.baseUrl shouldBe "https://example.com/v1"
    cfg.model shouldBe "chat-model"
    cfg.thinking shouldBe true
    cfg.thinkingParamStyle shouldBe LLMChatConfig.ThinkingStyleOpenAI
    cfg.temperature shouldBe 0.6
    cfg.timeoutMs shouldBe 15000
    cfg.maxTokens shouldBe 200
    cfg.maxTokensRich shouldBe 500
    cfg.maxChars shouldBe 45
    cfg.maxCharsRich shouldBe 220
    cfg.persona shouldBe "测试人设"
    cfg.contextSize shouldBe 14

    cfg.replyJudgePrompt shouldBe "测试裁判"
    cfg.replyRulesPrompt shouldBe "测试规矩"
    cfg.burstMs shouldBe 500L
    cfg.attentionMs shouldBe 30000L
    cfg.lullMs shouldBe 60000L
    cfg.thinkCooldownMs shouldBe 45000L
    cfg.waitForThink shouldBe false
    cfg.splitReplyInTwo shouldBe false
    cfg.softJunkGuard shouldBe false
    cfg.typingCharsPerSec shouldBe 20.0
    cfg.typingMaxMs shouldBe 1500
    cfg.replyInterruptMode shouldBe LLMChatConfig.ReplyInterruptNewerApproved
    cfg.immediateOnPrivate shouldBe false
    cfg.immediateOnAt shouldBe false
    cfg.debounceMs shouldBe 800
    cfg.shortImmediateWaitMs shouldBe 400L
    cfg.immediateOnQuoteBot shouldBe false
    cfg.interjectionBudgetEnabled shouldBe false
    cfg.interjectionDebounceMs shouldBe 900L
    cfg.interjectionMaxWaitMs shouldBe 3000L
    cfg.interjectionMaxPendingMsgs shouldBe 7
    cfg.judgeMaxLines shouldBe 3
    cfg.maxDeepLines shouldBe 1
    cfg.maxLightLines shouldBe 1
    cfg.lightReplyMaxChars shouldBe 24
    cfg.quoteReplyWhenInterleaved shouldBe false
    cfg.replyFrequency shouldBe 45

    cfg.useExpression shouldBe false
    cfg.expressionSampleSize shouldBe 5
    cfg.appendEmoji shouldBe true
    cfg.useVectorExpression shouldBe true
    cfg.useVectorEmoji shouldBe true
    cfg.vectorMinScore shouldBe 0.72

    cfg.visionMaxBytes shouldBe 2097152
    cfg.visionMaxSide shouldBe 1024
    cfg.visionMaxCount shouldBe 2
    cfg.visionDetail shouldBe "high"
    cfg.visionDownloadMaxBytes shouldBe 10485760
    cfg.visionMozJpegPath shouldBe "/opt/homebrew/opt/mozjpeg/bin/cjpeg"

    cfg.topicCard.contextSize shouldBe 14
    cfg.topicCard.batchSize shouldBe 5
    cfg.topicCard.batchIdleMs shouldBe 12000L
    cfg.topicCard.recallTopK shouldBe 4
    cfg.topicCard.minSemanticScore shouldBe 0.4 +- 0.001
    cfg.topicCard.freshestClusterSlackMinutes shouldBe 2
    cfg.topicCard.nearIdleHours shouldBe 36
    cfg.topicCard.maxPromptChars shouldBe 900
    cfg.topicCard.recapMaxPromptChars shouldBe 2000
    cfg.topicCard.recapMaxTokens shouldBe 400
    cfg.topicCard.recapMaxChars shouldBe 500
    cfg.replyGate.cooldownMs shouldBe 9000L
    cfg.replyGate.maxRepliesPerMin shouldBe 5
    cfg.replyGate.topicShiftQuietMessages shouldBe 2
    cfg.replyGate.topicShiftQuietMs shouldBe 30000L
    cfg.replyGate.nameShutMuteMs shouldBe 120000L
    cfg.replyGate.nameShutMuteAck shouldBe "嗯"
    cfg.replyGate.nameShutMutePhrases shouldBe List("闭嘴", "别说了")
    cfg.topicCard.social.enabled shouldBe true
    cfg.topicCard.social.maxPromptChars shouldBe 420
    cfg.topicCard.social.maxMentionedPeople shouldBe 2
    cfg.topicCard.social.maxRelations shouldBe 4
    cfg.topicCard.social.relationMinEvidence shouldBe 3
    cfg.topicCard.social.maxFamiliarityStep shouldBe 6
    cfg.topicCard.social.maxAffinityStep shouldBe 9
    cfg.topicCard.social.suppressTtlDays shouldBe 21
    cfg.topicCard.social.impressionIdleDays shouldBe 5
    cfg.topicCard.social.preferenceIdleDays shouldBe 14
    cfg.topicCard.social.addressIdleDays shouldBe 60
    cfg.topicCard.social.relationIdleDays shouldBe 20
    cfg.topicCard.social.strongRelationIdleDays shouldBe 75
    cfg.topicCard.social.maxFactsPerBucket shouldBe 6
    cfg.topicCard.social.maxAliasesPerPerson shouldBe 5
    cfg.topicCard.preference.enabled shouldBe true
    cfg.topicCard.preference.maxLearned shouldBe 24
    cfg.topicCard.preference.maxValenceStep shouldBe 8
    cfg.topicCard.preference.maxEngagementStep shouldBe 7
    cfg.topicCard.preference.minSemanticScore shouldBe 0.6 +- 0.001
    cfg.topicCard.preference.decayIdleDays shouldBe 14
    cfg.topicCard.preference.suppressTtlDays shouldBe 45
    cfg.topicCard.preference.maxPromptChars shouldBe 160
    cfg.topicCard.netSense.enabled shouldBe true
    cfg.topicCard.netSense.maxPromptTerms shouldBe 5
    cfg.topicCard.netSense.maxPromptChars shouldBe 400
    cfg.topicCard.netSense.nightlyMessageLimit shouldBe 80
    cfg.topicCard.netSense.fastReflectEnabled shouldBe false
    cfg.topicCard.netSense.fastNeighborLimit shouldBe 2
    cfg.topicCard.netSense.fastNeighborWindowMs shouldBe 60000L
    cfg.topicCard.netSense.fastReflectSignals shouldBe List("科普一下")
    cfg.topicCard.netSense.staleIdleDays shouldBe 45
    cfg.topicCard.netSense.staleMaxConfidence shouldBe 3
    cfg.autoDream shouldBe false
    cfg.dreamContextSize shouldBe 16
    cfg.dreamDayBoundaryHour shouldBe 3
    cfg.dreamDayBoundaryZone shouldBe "Asia/Tokyo"
    cfg.dreamMaxTopics shouldBe 2
    cfg.dreamPrompt shouldBe "做梦"

    cfg.reflectBaseUrl shouldBe "https://reflect.example.com/v1"
    cfg.reflectApiKey shouldBe "sk-reflect"
    cfg.reflectModel shouldBe "reflect-model"
    cfg.reflectThinking shouldBe false
    cfg.reflectReasoningEffort shouldBe "high"
    cfg.reflectMaxTokens shouldBe 4096
    cfg.reflectTimeoutMs shouldBe 90000

    cfg.embeddingBaseUrl shouldBe "http://127.0.0.1:11434/v1"
    cfg.embeddingApiKey shouldBe "ollama"
    cfg.embeddingModel shouldBe "bge-m3"

    cfg.focusGroups shouldBe List(List("group_1", "private_2"))
    cfg.focusContextSize shouldBe 9
    cfg.focusCoplan shouldBe true
  }

  "LLMChatConfig.readLegacyEngineName" should "ignore empty and topic_card aliases" in {
    LLMChatConfig.readLegacyEngineName(ConfigFactory.empty()) shouldBe None
    LLMChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "topic_card" }"""),
    ) shouldBe None
    LLMChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "topic-card" }"""),
    ) shouldBe None
  }

  it should "surface retired engine names for warning" in {
    LLMChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "mai_bot" }"""),
    ) shouldBe Some("mai_bot")
    LLMChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "neuron" }"""),
    ) shouldBe Some("neuron")
    LLMChatConfig.readLegacyEngineName(
      ConfigFactory.parseString("""memory { engine = "weird" }"""),
    ) shouldBe Some("weird")
  }
}
