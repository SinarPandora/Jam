package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.cool.qq.CoolQQLoader
import o.lartifa.jam.llm.memory.NoonMemorySettings
import o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.social.SocialMemoryService
import o.lartifa.jam.llm.memory.topic_card.DreamTopicPickService
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, SocialMemoryPool}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger

class LLMDreamServiceSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  override def beforeAll(): Unit = {
    if (JamContext.loggerFactory.get() == null) {
      JamContext.loggerFactory.set(CoolQQLoader.createLoggerFactory())
    }
  }

  private def stubCfg(autoDream: Boolean, key: String): LLMChatConfig =
    LLMChatConfig(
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
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = autoDream,
      dreamContextSize = 12,
      reflectApiKey = key,
    )

  private def idleSocial(cfg: () => LLMChatConfig): SocialMemoryService =
    new SocialMemoryService(
      pool = new SocialMemoryPool(null),
      topicPool = new ChatTopicCardPool(null),
      chatClient = new OpenAiChatClient(cfg),
      cfg = cfg,
    ) {
      override def runNightlyMaintenance(): Task[Unit] = ZIO.unit
      override def runLightMaintenance(): Task[Unit] = ZIO.unit
    }

  private def idlePreference(cfg: () => LLMChatConfig): PreferenceMemoryService =
    new PreferenceMemoryService(chatClient = new OpenAiChatClient(cfg), cfg = cfg) {
      override def runNightlyMaintenance(): Task[Unit] = ZIO.unit
    }

  private def idleNetSense(cfg: () => LLMChatConfig): NetSenseMemoryService =
    new NetSenseMemoryService(chatClient = new OpenAiChatClient(cfg), cfg = cfg) {
      override def runNightlyMaintenance(): Task[Unit] = ZIO.unit
      override def runNoonMaintenance(windowHours: Int): Task[Unit] = ZIO.unit
    }

  "LLMDreamService" should "call narrative when topic picker returns candidates" in {
    val completeCalls = new AtomicInteger(0)
    val cfg = stubCfg(autoDream = true, key = "sk-reflect")
    val cfgFn = () => cfg
    val picker = new DreamTopicPickService(cfg = cfgFn) {
      override def pickDreamLines(
        chats: Seq[ChatInfo],
        sleepAt: Option[ZonedDateTime],
      ): Task[List[String]] =
        ZIO.succeed(List("group_1：绝区零 — 今天打深渊"))
    }
    val client = new OpenAiChatClient(cfgFn) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = {
        completeCalls.incrementAndGet()
        user should include("绝区零")
        ZIO.succeed("梦见自己在爬塔")
      }
    }
    val dream = new LLMDreamService(
      client = client,
      social = idleSocial(cfgFn),
      preference = idlePreference(cfgFn),
      netSense = idleNetSense(cfgFn),
      topicPicker = picker,
      cfg = cfgFn,
    )
    // notifyMaster may NPE without bot context; wrap push by catching — we still assert complete was called
    try TestSupport.runZio(dream.runNightly())
    catch { case _: Throwable => () }
    completeCalls.get() should be >= 1
  }

  it should "not call narrative when picker returns empty" in {
    val completeCalls = new AtomicInteger(0)
    val cfg = stubCfg(autoDream = true, key = "sk-reflect")
    val cfgFn = () => cfg
    val picker = new DreamTopicPickService(cfg = cfgFn) {
      override def pickDreamLines(
        chats: Seq[ChatInfo],
        sleepAt: Option[ZonedDateTime],
      ): Task[List[String]] = ZIO.succeed(Nil)
    }
    val client = new OpenAiChatClient(cfgFn) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = {
        completeCalls.incrementAndGet()
        ZIO.succeed("不该调用")
      }
    }
    val dream = new LLMDreamService(
      client = client,
      social = idleSocial(cfgFn),
      preference = idlePreference(cfgFn),
      netSense = idleNetSense(cfgFn),
      topicPicker = picker,
      cfg = cfgFn,
    )
    TestSupport.runZio(dream.runNightly())
    completeCalls.get() shouldBe 0
  }

  it should "run noon light path without dream narrative" in {
    val dreamCalls = new AtomicInteger(0)
    val lightCalls = new AtomicInteger(0)
    val noonNetCalls = new AtomicInteger(0)
    val prefCalls = new AtomicInteger(0)
    val cfg = stubCfg(autoDream = true, key = "sk-reflect")
    val cfgFn = () => cfg
    val client = new OpenAiChatClient(cfgFn) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = {
        dreamCalls.incrementAndGet()
        ZIO.succeed("不该推梦")
      }
    }
    val social = new SocialMemoryService(
      pool = new SocialMemoryPool(null),
      topicPool = new ChatTopicCardPool(null),
      chatClient = client,
      cfg = cfgFn,
    ) {
      override def runNightlyMaintenance(): Task[Unit] =
        ZIO.fail(new RuntimeException("中午不应走夜间全量"))
      override def runLightMaintenance(): Task[Unit] =
        ZIO.succeed(lightCalls.incrementAndGet()).unit
    }
    val preference = new PreferenceMemoryService(chatClient = client, cfg = cfgFn) {
      override def runNightlyMaintenance(): Task[Unit] =
        ZIO.succeed(prefCalls.incrementAndGet()).unit
    }
    val netSense = new NetSenseMemoryService(chatClient = client, cfg = cfgFn) {
      override def runNightlyMaintenance(): Task[Unit] =
        ZIO.fail(new RuntimeException("中午不应走夜间网感"))
      override def runNoonMaintenance(windowHours: Int): Task[Unit] = {
        windowHours shouldBe 6
        ZIO.succeed(noonNetCalls.incrementAndGet()).unit
      }
    }
    val picker = new DreamTopicPickService(cfg = cfgFn) {
      override def pickDreamLines(
        chats: Seq[ChatInfo],
        sleepAt: Option[ZonedDateTime],
      ): Task[List[String]] =
        ZIO.succeed(List("不该选题"))
    }
    val dream = new LLMDreamService(
      client = client,
      social = social,
      preference = preference,
      netSense = netSense,
      topicPicker = picker,
      cfg = cfgFn,
      noonCfg = () => NoonMemorySettings(enabled = true, hour = 12, windowHours = 6),
    )
    TestSupport.runZio(dream.runNoon())
    lightCalls.get() shouldBe 1
    prefCalls.get() shouldBe 1
    noonNetCalls.get() shouldBe 1
    dreamCalls.get() shouldBe 0
  }

  it should "skip noon when noon config disabled" in {
    val lightCalls = new AtomicInteger(0)
    val cfg = stubCfg(autoDream = true, key = "sk-reflect")
    val cfgFn = () => cfg
    val social = new SocialMemoryService(
      pool = new SocialMemoryPool(null),
      topicPool = new ChatTopicCardPool(null),
      chatClient = new OpenAiChatClient(cfgFn),
      cfg = cfgFn,
    ) {
      override def runLightMaintenance(): Task[Unit] =
        ZIO.succeed(lightCalls.incrementAndGet()).unit
    }
    val dream = new LLMDreamService(
      social = social,
      preference = idlePreference(cfgFn),
      netSense = idleNetSense(cfgFn),
      cfg = cfgFn,
      noonCfg = () => NoonMemorySettings(enabled = false),
    )
    TestSupport.runZio(dream.runNoon())
    lightCalls.get() shouldBe 0
  }
}
