package o.lartifa.jam.llm.memory.preference

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardSettings}
import o.lartifa.jam.llm.{LlmChatConfig, OpenAiChatClient, OpenAiEmbeddingClient}
import o.lartifa.jam.pool.{BotPreferencePool, SocialMemoryPool}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.SqlDialect
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe, ZIO}

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class PreferenceMemoryServiceSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def baseCfg(embeddingModel: String = "bge-m3"): LlmChatConfig =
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
      embeddingBaseUrl = "http://localhost",
      embeddingApiKey = "sk-emb",
      embeddingModel = embeddingModel,
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.72,
      autoLearnJargon = false,
      visionMaxBytes = 1024 * 1024,
      visionMaxSide = 1024,
      visionMaxCount = 2,
      visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
      personMemoryBatchMs = 60_000,
      autoEventMemory = false,
      eventMemoryBatchSize = 10,
      eventMemoryBatchMs = 60_000,
      eventMemoryInjectLimit = 3,
      eventRetainMax = 10,
      personGraceAddressMs = 1000L,
      personGracePreferenceMs = 1000L,
      personGraceImpressionMs = 1000L,
      personSuppressTtlMs = 1000L,
      autoDream = false,
      dreamContextSize = 8,
      memoryEngine = "topic_card",
      reflectApiKey = "sk-reflect",
      topicCard = TopicCardSettings(
        preference = PreferenceSettings(enabled = true, minSemanticScore = 0.55),
      ),
    )

  private def withService[A](
    reflectReply: String,
    vectors: Map[String, Array[Float]] = Map.empty,
    llmCalls: AtomicInteger = new AtomicInteger(0),
  )(body: (PreferenceMemoryService, BotPreferencePool) => A): A = {
    Class.forName("org.h2.Driver")
    val hCfg = new HikariConfig()
    hCfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-pref-svc-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    hCfg.setDriverClassName("org.h2.Driver")
    hCfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(hCfg)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
        st.execute(
          """CREATE TABLE bot_preferences (
            |  id BIGSERIAL PRIMARY KEY,
            |  topic VARCHAR(80) DEFAULT '' NOT NULL,
            |  topic_key VARCHAR(80) DEFAULT '' NOT NULL,
            |  keywords TEXT DEFAULT '' NOT NULL,
            |  valence INT DEFAULT 0 NOT NULL,
            |  engagement INT DEFAULT 0 NOT NULL,
            |  reason VARCHAR(120) DEFAULT '' NOT NULL,
            |  origin VARCHAR(16) DEFAULT 'learned' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'active' NOT NULL,
            |  suppress_until TIMESTAMP,
            |  mention_count INT DEFAULT 0 NOT NULL,
            |  last_triggered_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  CONSTRAINT bot_preferences_topic_key_uid UNIQUE (topic_key)
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      // H2 无 pgvector 列：写库时忽略 embedding 字面量，但保留内存向量缓存测试语义护栏与点积匹配
      val pool = new BotPreferencePool(xa) {
        override def replaceInnate(
          drafts: Seq[(String, String, Int, Int, String, String, Option[String])],
          now: java.time.LocalDateTime,
        ): Task[Int] =
          super.replaceInnate(drafts.map(d => (d._1, d._2, d._3, d._4, d._5, d._6, None)), now)

        override def upsertMaster(
          topic: String,
          valence: Int,
          engagement: Int,
          reason: String,
          keywords: List[String],
          embeddingLiteral: Option[String],
          now: java.time.LocalDateTime,
        ): Task[Unit] =
          super.upsertMaster(topic, valence, engagement, reason, keywords, None, now)

        override def applyLearnedDelta(
          delta: PreferenceDelta,
          settings: PreferenceSettings,
          embeddingLiteral: Option[String],
          now: java.time.LocalDateTime,
        ): Task[Boolean] =
          super.applyLearnedDelta(delta, settings, None, now)
      }
      val cfg = baseCfg()
      val stubChat = new OpenAiChatClient(() => cfg) {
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
          llmCalls.incrementAndGet()
          ZIO.succeed(reflectReply)
        }
      }
      val stubEmb = new OpenAiEmbeddingClient(() => cfg) {
        override def embed(text: String): Task[Array[Float]] =
          ZIO.succeed(vectors.getOrElse(text.trim, Array.emptyFloatArray))
      }
      val svc = new PreferenceMemoryService(
        pool = pool,
        socialPool = new SocialMemoryPool(xa),
        chatClient = stubChat,
        embedder = stubEmb,
        cfg = () => cfg,
      )
      body(svc, pool)
    } finally ds.close()
  }

  "PreferenceMemoryService" should "skip observeBatch when bot did not speak" in {
    val calls = new AtomicInteger(0)
    withService(
      reflectReply = """{"items":[{"topic":"咖啡","valence_delta":10,"engagement_delta":8,"reason":"闻着香"}]}""",
      llmCalls = calls,
    ) { (svc, _) =>
      run(svc.observeBatch(List(IncomingLine(1L, 1001L, "群友", "今天喝咖啡", 1000L, isBot = false))))
      calls.get() shouldBe 0
    }
  }

  it should "block learned overwrite via semantic similarity to innate baseline and match via cached vectors" in {
    val pizzaVec = Array(1.0f, 0.0f, 0.0f)
    val similarPizzaVec = Array(0.98f, 0.19f, 0.0f) // cosine > 0.98
    val matchaVec = Array(0.0f, 1.0f, 0.0f)
    withService(
      reflectReply =
        """{"items":[
          |{"topic":"意式比萨","valence_delta":12,"engagement_delta":10,"reason":"试图翻盘"},
          |{"topic":"抹茶拿铁","valence_delta":12,"engagement_delta":10,"reason":"喝起来顺口"}
          |]}""".stripMargin,
      vectors = Map(
        "披萨" -> pizzaVec,
        "意式比萨" -> similarPizzaVec,
        "抹茶拿铁" -> matchaVec,
      ),
    ) { (svc, pool) =>
      run(svc.syncInnateFromPersona("讨厌的食物：披萨")) shouldBe 1
      run(
        svc.observeBatch(
          List(
            IncomingLine(1L, 1001L, "群友", "聊聊吃的", 1000L, isBot = false),
            IncomingLine(2L, 9L, "你", "抹茶拿铁还不错", 1100L, isBot = true),
          ),
        ),
      )
      // 近义「意式比萨」被向量护栏挡住，不落库
      run(pool.findByTopicKey("意式比萨")) shouldBe None
      run(pool.findByTopicKey("抹茶拿铁")) shouldBe defined

      // 字面未提「抹茶拿铁」，靠 A 区现成话题向量做零 API 余弦点积命中
      val promptBits = svc.buildPromptBits("今天点一杯暖暖的", topicEmbedding = Some(Array(0.05f, 0.99f, 0.0f)))
      promptBits shouldBe defined
      promptBits.get should include("抹茶拿铁")

      // 先天「披萨」参与裁判软信号，但不重复注入 buildPromptBits（避免与 persona_facts 重复）
      svc.buildJudgeHint("晚上要不要点披萨") should include("披萨")
      svc.buildPromptBits("晚上要不要点披萨") shouldBe None
    }
  }
}
