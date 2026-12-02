package o.lartifa.jam.llm.memory.topic_card

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.cool.qq.CoolQQLoader
import o.lartifa.jam.llm.memory.MemoryPromptBits
import o.lartifa.jam.llm.{ChatDebouncer, LlmChatConfig, OpenAiChatClient, OpenAiEmbeddingClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe, ZIO}

import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import zio.blocks.sql.*

class TopicCardMemoryEngineSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  override def beforeAll(): Unit = {
    if (JamContext.loggerFactory.get() == null) {
      JamContext.loggerFactory.set(CoolQQLoader.createLoggerFactory())
    }
  }

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def baseCfg(topic: TopicCardSettings = TopicCardSettings(batchSize = 4, drainTimeoutMs = 500L)): LlmChatConfig =
    LlmChatConfig(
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
      eventMemoryInjectLimit = 0,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "topic_card",
      topicCard = topic,
      reflectApiKey = "sk-reflect",
    )

  private def withEngine[A](
    reflectJson: String,
    now: LocalDateTime,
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
      run(xa.connect {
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
      val pool = new ChatTopicCardPool(xa)
      val chat = ChatInfo("group", 88L)
      val clock = new AtomicLong(now.atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli)
      val stubChat = new OpenAiChatClient(() => baseCfg()) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int] = None,
          webSearch: Boolean = false,
          images: List[String] = Nil,
          imageDetail: String = "low",
          reflect: Boolean = false,
          deepThink: Boolean = false,
        ): Task[String] = ZIO.succeed(reflectJson)
      }
      val buffer = run(TopicCardBuffer.make(new ChatDebouncer()))
      val engine = new TopicCardMemoryEngine(
        pool = pool,
        embedder = new OpenAiEmbeddingClient(() => baseCfg()),
        chatClient = stubChat,
        buffer = buffer,
        cfg = () => baseCfg(),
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

  "TopicCardMemoryEngine" should "flush a full batch via reflect into multiple topic cards" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 0)
    val json =
      """[
        |  {"op":"create","title":"绝区零","summary":"大家在聊新活动","participants":["用户1","用户2"],"message_count":2},
        |  {"op":"create","title":"拔电源","summary":"有人在开玩笑","participants":["用户3"],"message_count":2}
        |]""".stripMargin
    withEngine(json, now) { (engine, pool, chat) =>
      val lines = List(
        IncomingLine(1, 1, "用户1", "绝区零新活动来了", now.toEpochSecond(java.time.ZoneOffset.ofHours(8)) * 1000),
        IncomingLine(2, 2, "用户2", "我也想打", now.toEpochSecond(java.time.ZoneOffset.ofHours(8)) * 1000),
        IncomingLine(3, 3, "用户3", "别拔电源啊", now.toEpochSecond(java.time.ZoneOffset.ofHours(8)) * 1000),
        IncomingLine(4, 3, "用户3", "开玩笑的", now.toEpochSecond(java.time.ZoneOffset.ofHours(8)) * 1000),
      )
      run(engine.flushBatch(chat, lines))
      val cards = run(pool.listLatest(chat, 10))
      cards.map(_.title).toSet shouldBe Set("绝区零", "拔电源")

      val bits = run(
        engine.loadForPrompt(
          chat,
          groupMsg(99, "绝区零好玩吗", 1L, chat.chatId),
          recentLines = Seq("绝区零新活动来了"),
          currentText = "绝区零好玩吗",
        ),
      )
      bits.isRecap shouldBe false
      bits.eventMemory should include("绝区零")
    }
  }

  it should "detect noon recap and return relaxed prompt bits" in {
    val now = LocalDateTime.of(2026, 12, 2, 15, 30)
    withEngine("[]", now) { (engine, pool, chat) =>
      val noon = LocalDateTime.of(2026, 12, 2, 12, 10)
      run(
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
      val bits: MemoryPromptBits = run(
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
}
