package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.database.ChatTopicCardHit
import o.lartifa.jam.llm.memory.MemoryPromptBits
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferenceSettings}
import o.lartifa.jam.llm.memory.social.{SocialMemoryService, SocialSettings}
import o.lartifa.jam.llm.{ChatDebouncer, ChatPromptBuilder, LLMChatConfig, OpenAiChatClient, OpenAiEmbeddingClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.ChatTopicCardPool
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Duration, Runtime, Task, Unsafe, ZIO}

import java.time.{LocalDateTime, ZoneId}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import zio.blocks.sql.*

class TopicCardMemoryEngineSpec extends AnyFlatSpec with Matchers {



  private def quietTopic(
    batchSize: Int = 4,
    drainTimeoutMs: Long = 500L,
    batchIdleMs: Long = 25_000L,
  ): TopicCardSettings =
    TopicCardSettings(
      batchSize = batchSize,
      drainTimeoutMs = drainTimeoutMs,
      batchIdleMs = batchIdleMs,
      social = SocialSettings(enabled = false),
      preference = PreferenceSettings(enabled = false),
      netSense = o.lartifa.jam.llm.memory.net_sense.NetSenseSettings(enabled = false),
    )

  private def baseCfg(
    topic: TopicCardSettings = quietTopic(),
    embeddingModel: String = "",
  ): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "测试人设",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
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
      embeddingModel = embeddingModel,
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,

      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = false,
      dreamContextSize = 12,
      topicCard = topic,
      reflectApiKey = "sk-reflect",
    )

  private def withEngine[A](
    reflectTask: => Task[String],
    now: LocalDateTime,
    topic: TopicCardSettings = quietTopic(),
    embeddingModel: String = "",
    embedderOverride: Option[OpenAiEmbeddingClient] = None,
    poolFactory: TransactorZIO => ChatTopicCardPool = xa => new ChatTopicCardPool(xa),
  )(body: (TopicCardMemoryEngine, ChatTopicCardPool, ChatInfo) => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-tc-engine-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      TestSupport.runZio(xa.connect {
        sql"""
          CREATE TABLE chat_topic_cards (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL,
            chat_id BIGINT NOT NULL,
            title VARCHAR(120) NOT NULL,
            summary TEXT NOT NULL,
            participants TEXT NOT NULL DEFAULT '',
            message_count INT NOT NULL DEFAULT 1,
            first_msg_id BIGINT NOT NULL DEFAULT 0,
            last_msg_id BIGINT NOT NULL DEFAULT 0,
            started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            last_active_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
          )
        """.update
      })
      val pool = poolFactory(xa)
      val chat = ChatInfo("group", 88L)
      val clock = new AtomicLong(now.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli)
      val appCfg = baseCfg(topic = topic, embeddingModel = embeddingModel)
      val stubChat = new OpenAiChatClient(() => appCfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int] = None,
          webSearch: Boolean = false,
          images: List[String] = Nil,
          imageDetail: String = "low",
          reflect: Boolean = false,
          deepThink: Boolean = false,
        ): Task[String] = reflectTask
      }
      val buffer = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer()))
      // 单测默认关掉社交；仍注入同一 cfg，避免走到未初始化的 LLMChatConfig.config
      val socialSvc = new SocialMemoryService(
        topicPool = pool,
        chatClient = stubChat,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
      )
      val preferenceSvc = new PreferenceMemoryService(
        chatClient = stubChat,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
      )
      val netSenseSvc = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(
        chatClient = stubChat,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
      )
      val engine = new TopicCardMemoryEngine(
        pool = pool,
        embedder = embedderOverride.getOrElse(new OpenAiEmbeddingClient(() => appCfg)),
        chatClient = stubChat,
        buffer = buffer,
        social = socialSvc,
        preference = preferenceSvc,
        netSense = netSenseSvc,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
      )
      body(engine, pool, chat)
    } finally ds.close()
  }

  private def groupMsg(id: Long, text: String, sender: Long, groupId: Long): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender, nickname = Some(s"用户$sender")),
      outbound = null.asInstanceOf[OutboundGateway],
    )

  "TopicCardMemoryEngine" should "observeIncoming until batchSize, skip water words, and split topics via reflect" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 0)
    val json =
      """[
        |  {"op":"create","title":"绝区零","summary":"大家在聊新活动","participants":["用户1","用户2"],"message_count":2},
        |  {"op":"create","title":"拔电源","summary":"有人在开玩笑","participants":["用户3"],"message_count":2}
        |]""".stripMargin
    withEngine(ZIO.succeed(json), now, topic = quietTopic(batchSize = 3, batchIdleMs = 60_000L)) {
      (engine, pool, chat) =>
        // 水词不应计入批次（纯图自 JAM-196 起会计入，这里改用仍过滤的水词）
        TestSupport.runZio(engine.observeIncoming(groupMsg(1, "哈哈", 1L, chat.chatId), "哈哈"))
        TestSupport.runZio(engine.observeIncoming(groupMsg(2, "嗯", 1L, chat.chatId), "嗯"))
        TestSupport.runZio(pool.listLatest(chat, 10)) shouldBe empty

        // 连续 3 条有效发言，Bot 全程沉默，第 3 条满批自动触发 reflect 写库
        TestSupport.runZio(engine.observeIncoming(groupMsg(3, "绝区零新活动来了", 1L, chat.chatId), "绝区零新活动来了"))
        TestSupport.runZio(engine.observeIncoming(groupMsg(4, "我也想打新活动", 2L, chat.chatId), "我也想打新活动"))
        TestSupport.runZio(pool.listLatest(chat, 10)) shouldBe empty

        TestSupport.runZio(engine.observeIncoming(groupMsg(5, "别拔电源啊开玩笑的", 3L, chat.chatId), "别拔电源啊开玩笑的"))
        val cards = TestSupport.runZio(pool.listLatest(chat, 10))
        cards.map(_.title).toSet shouldBe Set("绝区零", "拔电源")

        val bits = TestSupport.runZio(
          engine.loadForPrompt(
            chat,
            groupMsg(99, "绝区零好玩吗", 1L, chat.chatId),
            recentLines = Seq("用户1：绝区零新活动来了"),
            currentText = "绝区零好玩吗",
          ),
        )
        bits.isRecap shouldBe false
        bits.eventMemory should include("绝区零")
    }
  }

  it should "not create fallback card when reflect explicitly returns [] for water chat" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 0)
    withEngine(ZIO.succeed("[]"), now, topic = quietTopic(batchSize = 2, batchIdleMs = 60_000L)) {
      (engine, pool, chat) =>
        TestSupport.runZio(engine.observeIncoming(groupMsg(1, "我路过一下", 1L, chat.chatId), "我路过一下"))
        TestSupport.runZio(engine.observeIncoming(groupMsg(2, "我也路过一下", 2L, chat.chatId), "我也路过一下"))
        TestSupport.runZio(pool.listLatest(chat, 10)) shouldBe empty
    }
  }

  it should "recall by vector, clean image CQ from query, and rerank with recency" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 0)
    val seenQuery = new AtomicReference[String]("")
    val stubEmbedder = new OpenAiEmbeddingClient(() => baseCfg(embeddingModel = "bge-m3")) {
      override def embed(text: String): Task[Array[Float]] = {
        seenQuery.set(text)
        ZIO.succeed(Array(1.0f, 0.0f, 0.0f))
      }
    }
    val fakePoolFactory: TransactorZIO => ChatTopicCardPool = xa =>
      new ChatTopicCardPool(xa) {
        override def recallByVector(
          chat: ChatInfo,
          queryLiteral: String,
          limit: Int,
          maxDistance: Double,
        ): Task[Seq[ChatTopicCardHit]] =
          ZIO.succeed(
            Seq(
              ChatTopicCardHit(
                id = 1L,
                chatType = chat.chatType,
                chatId = chat.chatId,
                title = "三天前旧话题",
                summary = "旧内容",
                participants = "甲",
                messageCount = 2,
                firstMsgId = 1L,
                lastMsgId = 2L,
                startedAt = now.minusHours(72),
                lastActiveAt = now.minusHours(72),
                updatedAt = now.minusHours(72),
                distance = 0.12, // sim = 0.88
              ),
              ChatTopicCardHit(
                id = 2L,
                chatType = chat.chatType,
                chatId = chat.chatId,
                title = "刚才绝区零",
                summary = "大家刚聊完新图",
                participants = "乙",
                messageCount = 5,
                firstMsgId = 3L,
                lastMsgId = 7L,
                startedAt = now.minusMinutes(30),
                lastActiveAt = now.minusMinutes(10),
                updatedAt = now.minusMinutes(10),
                distance = 0.20, // sim = 0.80，但新鲜度高应排第一
              ),
            ),
          )
      }

    withEngine(
      ZIO.succeed("[]"),
      now,
      // deepRecallMinScore=0：关掉远景穿透，只验近景 rerank（旧卡 sim 更高但会被新鲜度压下去）
      topic = quietTopic().copy(recallTopK = 1, minSemanticScore = 0.32, deepRecallMinScore = 0.0),
      embeddingModel = "bge-m3",
      embedderOverride = Some(stubEmbedder),
      poolFactory = fakePoolFactory,
    ) { (engine, _, chat) =>
      val bits = TestSupport.runZio(
        engine.loadForPrompt(
          chat,
          groupMsg(10, "绝区零[CQ:image,file=x.png]好玩吗", 1L, chat.chatId),
          recentLines = Seq("用户1：旧消息", "用户2：最新消息[CQ:image,file=y.png]"),
          currentText = "绝区零[CQ:image,file=x.png]好玩吗",
        ),
      )
      seenQuery.get() should not include "[CQ:image"
      seenQuery.get() should include("最新消息")
      bits.eventMemory should include("刚才绝区零")
      bits.eventMemory should not include "三天前旧话题"
    }
  }

  it should "detect noon recap and return relaxed prompt bits" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 30)
    withEngine(ZIO.succeed("[]"), now) { (engine, pool, chat) =>
      val noon = LocalDateTime.of(2026, 12, 2, 12, 10)
      TestSupport.runZio(
        pool.insertCard(
          chat = chat,
          title = "中午闲聊",
          summary = "中午聊了午饭和绝区零",
          participants = "甲、乙",
          messageCount = 4,
          firstMsgId = 1L,
          lastMsgId = 4L,
          embeddingLiteral = None,
          startedAt = noon.minusMinutes(20),
          lastActiveAt = noon,
        ),
      )
      val bits: MemoryPromptBits = TestSupport.runZio(
        engine.loadForPrompt(
          chat,
          groupMsg(100, "总结一下今天中午大家都说了什么", 1L, chat.chatId),
          recentLines = Nil,
          currentText = "总结一下今天中午大家都说了什么",
        ),
      )
      bits.isRecap shouldBe true
      bits.eventHeaderOverride.isDefined shouldBe true
      bits.eventHeaderOverride.get should include("今天中午")
      bits.recapMaxTokens shouldBe Some(360)
      bits.recapMaxChars shouldBe Some(450)
      bits.eventMemory should include("中午闲聊")
    }
  }

  it should "keep recap header in prompt even when no cards exist in the requested time range" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 30)
    withEngine(ZIO.succeed("[]"), now) { (engine, _, chat) =>
      val msg = groupMsg(101, "总结一下今天中午大家都说了什么", 1L, chat.chatId)
      val bits = TestSupport.runZio(engine.loadForPrompt(chat, msg, recentLines = Nil, currentText = msg.message))
      bits.isRecap shouldBe true
      bits.eventMemory should include("暂无话题记录")

      val built = ChatPromptBuilder.build(
        persona = "人设",
        history = Nil,
        current = msg,
        botSelfId = 9L,
        eventMemory = bits.eventMemory,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap,
      )
      built.system should include("今天中午")
      built.system should include("如实说没印象")
      built.system should include("暂无话题记录")
    }
  }

  it should "not drop buffered messages when drainAndFlush times out before reflect finishes" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 30)
    val slowReflect =
      ZIO.sleep(Duration.fromMillis(180)) *>
        ZIO.succeed("""[{"op":"create","title":"慢速话题","summary":"超时后依然落库","participants":["用户1"],"message_count":1}]""")
    withEngine(
      slowReflect,
      now,
      topic = quietTopic(batchSize = 8, batchIdleMs = 60_000L, drainTimeoutMs = 30L),
    ) { (engine, pool, chat) =>
      TestSupport.runZio(engine.observeIncoming(groupMsg(200, "这是一条待冲刷的有效话题消息", 1L, chat.chatId), "这是一条待冲刷的有效话题消息"))
      // 30ms 超时先返回，不阻塞回复
      TestSupport.runZio(engine.drainAndFlush(chat, timeoutMs = 30L))
      // 后台 fiber 不应被中断，稍等后卡片仍应落库
      TestSupport.runZio(ZIO.sleep(Duration.fromMillis(350)))
      val cards = TestSupport.runZio(pool.listLatest(chat, 10))
      cards.map(_.title) should contain("慢速话题")
    }
  }

  it should "drop stale topic cards from near view when near_idle_hours elapsed" in {
    val now = LocalDateTime.of(2026, 12, 8, 17, 0)
    withEngine(
      ZIO.succeed("[]"),
      now,
      topic = quietTopic().copy(nearIdleHours = 24, recallTopK = 3),
    ) { (engine, pool, chat) =>
      TestSupport.runZio(
        pool.insertCard(
          chat = chat,
          title = "三天前旧话",
          summary = "隔了很久的话题",
          participants = "甲",
          messageCount = 3,
          firstMsgId = 1L,
          lastMsgId = 3L,
          embeddingLiteral = None,
          startedAt = now.minusHours(72),
          lastActiveAt = now.minusHours(50),
        ),
      )
      val bits = TestSupport.runZio(
        engine.loadForPrompt(
          chat,
          groupMsg(10, "在吗", 1L, chat.chatId),
          recentLines = Nil,
          currentText = "在吗",
        ),
      )
      bits.isRecap shouldBe false
      bits.eventMemory shouldBe ""
      // 库里的卡还在，只是不注入
      TestSupport.runZio(pool.listLatest(chat, 10)).map(_.title) should contain("三天前旧话")
    }
  }

  it should "still inject stale cards on recap path despite near_idle_hours" in {
    val now = LocalDateTime.of(2026, 12, 8, 17, 0)
    withEngine(
      ZIO.succeed("[]"),
      now,
      topic = quietTopic().copy(nearIdleHours = 24),
    ) { (engine, pool, chat) =>
      val yesterdayNoon = LocalDateTime.of(2026, 12, 7, 12, 10)
      TestSupport.runZio(
        pool.insertCard(
          chat = chat,
          title = "昨天午饭",
          summary = "聊了吃什么",
          participants = "甲",
          messageCount = 4,
          firstMsgId = 1L,
          lastMsgId = 4L,
          embeddingLiteral = None,
          startedAt = yesterdayNoon.minusMinutes(20),
          lastActiveAt = yesterdayNoon,
        ),
      )
      val bits = TestSupport.runZio(
        engine.loadForPrompt(
          chat,
          groupMsg(100, "昨天中午讨论了什么总结一下", 1L, chat.chatId),
          recentLines = Nil,
          currentText = "昨天中午讨论了什么总结一下",
        ),
      )
      bits.isRecap shouldBe true
      bits.eventMemory should include("昨天午饭")
    }
  }

  it should "resolve preferredName from socialPool in observeIncoming when social is enabled" in {
    val now = LocalDateTime.of(2026, 12, 8, 17, 0)
    val captured = new AtomicReference[String]("")
    val stubSocialPool = new o.lartifa.jam.pool.SocialMemoryPool(null) {
      override def getProfile(qqId: Long): Task[Option[o.lartifa.jam.database.SocialProfileRecord]] =
        ZIO.succeed(
          if (qqId == 42L)
            Some(o.lartifa.jam.database.SocialProfileRecord(qqId = 42L, preferredName = "习子", lastSeenAt = now, updatedAt = now))
          else None,
        )
    }
    val topic = quietTopic(batchSize = 1).copy(social = SocialSettings(enabled = true))
    val cfg = baseCfg(topic = topic)
    val stubClient = new OpenAiChatClient(() => cfg) {
      override def complete(s: String, u: String, m: Option[Int], w: Boolean, i: List[String], d: String, r: Boolean, dt: Boolean): Task[String] =
        ZIO.succeed { captured.set(u); "[]" }
    }
    val buffer = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer()))
    val engine = new TopicCardMemoryEngine(
      pool = new ChatTopicCardPool(null) {
        override def listRecentForMerge(chat: ChatInfo, since: LocalDateTime, limit: Int): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] =
          ZIO.succeed(Nil)
        override def listLatest(c: ChatInfo, l: Int): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] = ZIO.succeed(Nil)
      },
      chatClient = stubClient,
      buffer = buffer,
      social = new SocialMemoryService(pool = stubSocialPool, chatClient = stubClient, cfg = () => cfg) {
        override def touchIncoming(event: o.lartifa.jam.onebot.domain.ChatMessage): Task[Unit] = ZIO.unit
        override def observeBatch(chat: ChatInfo, lines: List[IncomingLine]): Task[Unit] = ZIO.unit
      },
      preference = new PreferenceMemoryService(chatClient = stubClient, cfg = () => cfg),
      netSense = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(chatClient = stubClient, cfg = () => cfg),
      socialPool = stubSocialPool,
      cfg = () => cfg,
    )
    val msg = groupMsg(10L, "下班了好累", 42L, 88L).copy(sender = SenderInfo(42L, nickname = Some("神父今天填坑了吗")))
    TestSupport.runZio(engine.observeIncoming(msg, "下班了好累"))
    captured.get() should include("习子：下班了好累")
    captured.get() should not include "神父今天填坑了吗"
  }
}
