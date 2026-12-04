package o.lartifa.jam.llm.memory.net_sense

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.llm.LlmChatConfig
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardSettings}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.NetSensePool
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import zio.blocks.sql.*

class NetSenseMemoryServiceSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def baseCfg(netSense: NetSenseSettings): LlmChatConfig =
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
      topicCard = TopicCardSettings(netSense = netSense),
      reflectApiKey = "",
    )

  private def withService[A](body: (NetSensePool, NetSenseMemoryService, AtomicReference[LlmChatConfig]) => A): A = {
    Class.forName("org.h2.Driver")
    val hikari = new HikariConfig()
    hikari.setJdbcUrl(
      s"jdbc:h2:mem:jam-netsense-svc-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    hikari.setDriverClassName("org.h2.Driver")
    hikari.setMaximumPoolSize(2)
    val ds = new HikariDataSource(hikari)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
        st.execute(
          """CREATE TABLE net_sense_terms (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR DEFAULT '' NOT NULL,
            |  chat_id BIGINT DEFAULT -1 NOT NULL,
            |  term VARCHAR(80) DEFAULT '' NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  meaning VARCHAR(200) DEFAULT '' NOT NULL,
            |  source VARCHAR(32) DEFAULT 'manual' NOT NULL,
            |  confidence INT DEFAULT 3 NOT NULL,
            |  hit_count INT DEFAULT 0 NOT NULL,
            |  suppress_until TIMESTAMP,
            |  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      val pool = new NetSensePool(xa)
      val cfgRef = new AtomicReference(
        baseCfg(NetSenseSettings(enabled = true, taughtConfidence = 3, maxPromptTerms = 4)),
      )
      val svc = new NetSenseMemoryService(
        pool = pool,
        cfg = () => cfgRef.get(),
        nowMs = () => 1_733_328_000_000L,
      )
      body(pool, svc, cfgRef)
    } finally ds.close()
  }

  "NetSenseMemoryService" should "fast-lane teach and inject matched terms" in withService {
    (pool, svc, _) =>
      val chat = ChatInfo(MessageType.GROUP, 99L)
      run(
        svc.observeFastTurn(
          chat,
          IncomingLine(1L, 2L, "甲", "绝绝子就是特别好", 1_733_328_000_000L),
        ),
      )
      val row = run(pool.findByTerm(chat, "绝绝子")).get
      row.meaning shouldBe "特别好"
      row.source shouldBe NetSenseSources.TaughtByUser
      row.confidence shouldBe 3

      val bits = run(svc.buildPromptBits(chat, Seq("刚才聊梗"), "今天绝绝子"))
      bits.get should include("绝绝子：特别好")
  }

  it should "skip work when disabled" in withService { (pool, svc, cfgRef) =>
    cfgRef.set(baseCfg(NetSenseSettings(enabled = false)))
    val chat = ChatInfo(MessageType.GROUP, 11L)
    run(
      svc.observeFastTurn(
        chat,
        IncomingLine(1L, 2L, "甲", "绝绝子就是特别好", 1L),
      ),
    )
    run(pool.findByTerm(chat, "绝绝子")) shouldBe None
    run(svc.buildPromptBits(chat, Nil, "绝绝子")) shouldBe None
  }
}
