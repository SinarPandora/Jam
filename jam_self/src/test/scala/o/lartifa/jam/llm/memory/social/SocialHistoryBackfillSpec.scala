package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.testing.TestSupport
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.llm.memory.topic_card.TopicCardSettings
import o.lartifa.jam.llm.memory.preference.PreferenceSettings
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.pool.SocialMemoryPool
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.UUID
import zio.blocks.sql.*

class SocialHistoryBackfillSpec extends AnyFlatSpec with Matchers {

  private def testCfg: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "t",
      contextSize = 4,
      temperature = 0.2,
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
      vectorMinScore = 0.3,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = false,
      dreamContextSize = 4,
      topicCard = TopicCardSettings(
        social = SocialSettings(enabled = true),
        preference = PreferenceSettings(enabled = false),
      ),
      reflectApiKey = "sk-reflect",
    )

  private def withEnv[A](body: (SocialMemoryPool, TransactorZIO, LocalDateTime) => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-social-backfill-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;NON_KEYWORDS=VALUE,TYPE",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
        st.execute(
          """CREATE TABLE social_profiles (
            |  qq_id BIGINT PRIMARY KEY,
            |  preferred_name VARCHAR(80) DEFAULT '' NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  familiarity INT DEFAULT 10 NOT NULL,
            |  affinity INT DEFAULT 0 NOT NULL,
            |  stance VARCHAR(160) DEFAULT '' NOT NULL,
            |  stance_source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  interaction_count INT DEFAULT 0 NOT NULL,
            |  last_seen_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_profile_facts (
            |  id BIGSERIAL PRIMARY KEY,
            |  qq_id BIGINT NOT NULL,
            |  kind VARCHAR(16) DEFAULT 'preference' NOT NULL,
            |  content TEXT DEFAULT '' NOT NULL,
            |  source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'active' NOT NULL,
            |  suppress_until TIMESTAMP,
            |  last_confirmed_at TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP NOT NULL,
            |  scope VARCHAR(16) DEFAULT 'global' NOT NULL,
            |  source_chat VARCHAR(64) DEFAULT '' NOT NULL,
            |  memory_tier VARCHAR(16) DEFAULT 'hot' NOT NULL,
            |  confirm_count INT DEFAULT 1 NOT NULL
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_relations (
            |  id BIGSERIAL PRIMARY KEY,
            |  user_a BIGINT NOT NULL,
            |  user_b BIGINT NOT NULL,
            |  relation VARCHAR(200) DEFAULT '' NOT NULL,
            |  evidence_count INT DEFAULT 1 NOT NULL,
            |  source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  last_seen_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  scope VARCHAR(16) DEFAULT 'chat' NOT NULL,
            |  source_chat VARCHAR(64) DEFAULT '' NOT NULL,
            |  seen_chats TEXT DEFAULT '' NOT NULL,
            |  CONSTRAINT social_relations_pair_uid UNIQUE (user_a, user_b)
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_pending_profiles (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR(16) NOT NULL,
            |  chat_id BIGINT NOT NULL,
            |  name VARCHAR(80) NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  facts TEXT DEFAULT '' NOT NULL,
            |  introducer_qq BIGINT DEFAULT 0 NOT NULL,
            |  relation_hint VARCHAR(200) DEFAULT '' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'pending' NOT NULL,
            |  claimed_qq BIGINT,
            |  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE chat_topic_cards (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR NOT NULL,
            |  chat_id BIGINT NOT NULL,
            |  title VARCHAR(120) NOT NULL,
            |  summary TEXT NOT NULL,
            |  participants TEXT NOT NULL DEFAULT '',
            |  message_count INT NOT NULL DEFAULT 1,
            |  first_msg_id BIGINT NOT NULL DEFAULT 0,
            |  last_msg_id BIGINT NOT NULL DEFAULT 0,
            |  started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            |  last_active_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            |  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            |)""".stripMargin,
        )
      } finally conn.close()
      val tx = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      body(new SocialMemoryPool(tx), tx, LocalDateTime.of(2026, 12, 11, 20, 0))
    } finally ds.close()
  }

  "SocialHistoryBackfill" should "把 mushroom 专名事实写入冷档案且重复跑幂等" in withEnv { (pool, tx, now) =>
    val qq = 3985404603L
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(qqId = qq, preferredName = Some("马雅茹")))),
        SocialSettings(),
        now,
      ),
    )
    val oldAt = now.minusDays(40)
    TestSupport.runZio(
      tx.connect {
        sql"""
          INSERT INTO chat_topic_cards (
            chat_type, chat_id, title, summary, participants, message_count,
            first_msg_id, last_msg_id, started_at, last_active_at, updated_at
          ) VALUES (
            'group', 1, 'mushroom 是马雅茹的猫',
            '马雅茹说 mushroom 是 13 岁孟加拉混血猫',
            '马雅茹', 4, 1, 4, $oldAt, $oldAt, $oldAt
          )
        """.update
      },
    )
    val client =
      new OpenAiChatClient(() => testCfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int] = None,
          webSearch: Boolean = false,
          images: List[String] = Nil,
          imageDetail: String = "low",
          reflect: Boolean = false,
          deepThink: Boolean = false,
        ): Task[String] =
          ZIO.succeed(
            """{"facts":[{"qq_id":3985404603,"kind":"preference","content":"养了13岁孟加拉混血猫 mushroom"}]}""",
          )
      }
    val backfill =
      new SocialHistoryBackfill(
        pool = pool,
        chatClient = client,
        transactor = tx,
        cfg = () => testCfg,
        now = () => now,
      )
    val first = TestSupport.runZio(backfill.run(onlyQQ = Some(qq), cardLimit = 50))
    first.writtenFacts shouldBe 1
    val facts1 = TestSupport.runZio(pool.listActiveFactsFor(qq))
    facts1.map(_.content) should contain("养了13岁孟加拉混血猫 mushroom")
    facts1.find(_.content.contains("mushroom")).map(_.memoryTier) shouldBe Some(SocialKinds.TierCold)

    val second = TestSupport.runZio(backfill.run(onlyQQ = Some(qq), cardLimit = 50))
    second.writtenFacts shouldBe 0
    second.skippedDuplicate shouldBe 1
    TestSupport.runZio(pool.listActiveFactsFor(qq)).count(_.content.contains("mushroom")) shouldBe 1
  }

  it should "分批扫完超过 8 张的旧卡并跳过被抑制词" in withEnv { (pool, tx, now) =>
    val qq = 8801L
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(qqId = qq, preferredName = Some("阿明")))),
        SocialSettings(),
        now,
      ),
    )
    TestSupport.runZio(pool.suppressByKeyword(qq, "前任", ttlDays = 30, now = now))
    (1 to 10).foreach { idx =>
      val ts = now.minusDays(30 + idx.toLong)
      TestSupport.runZio(
        tx.connect {
          sql"""
            INSERT INTO chat_topic_cards (
              chat_type, chat_id, title, summary, participants, message_count,
              first_msg_id, last_msg_id, started_at, last_active_at, updated_at
            ) VALUES (
              'group', 2, ${s"话题$idx"}, ${s"阿明聊到编号$idx"},
              '阿明', 2, $idx, $idx, $ts, $ts, $ts
            )
          """.update
        },
      )
    }
    var calls = 0
    val client =
      new OpenAiChatClient(() => testCfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int] = None,
          webSearch: Boolean = false,
          images: List[String] = Nil,
          imageDetail: String = "low",
          reflect: Boolean = false,
          deepThink: Boolean = false,
        ): Task[String] = {
          calls += 1
          if (user.contains("话题9"))
            ZIO.succeed(
              """{"facts":[{"qq_id":8801,"kind":"preference","content":"养了柯基叫土豆"},{"qq_id":8801,"kind":"preference","content":"讨厌提旧前任"}]}""",
            )
          else ZIO.succeed("""{"facts":[]}""")
        }
      }
    val backfill = new SocialHistoryBackfill(pool = pool, chatClient = client, transactor = tx, cfg = () => testCfg, now = () => now)
    val res = TestSupport.runZio(backfill.run(onlyQQ = Some(qq), cardLimit = 50, batchSize = 8))
    calls shouldBe 2
    res.writtenFacts shouldBe 1
    res.skippedDuplicate shouldBe 1
    val saved = TestSupport.runZio(pool.listActiveFactsFor(qq)).map(_.content)
    saved should contain("养了柯基叫土豆")
    saved.exists(_.contains("前任")) shouldBe false
  }
}
