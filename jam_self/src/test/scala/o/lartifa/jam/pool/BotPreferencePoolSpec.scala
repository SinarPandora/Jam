package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.llm.memory.preference.{
  PreferenceDelta,
  PreferenceOrigins,
  PreferenceSettings,
  PreferenceTopicKey,
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import zio.blocks.sql.SqlDialect
import _root_.zio.{Runtime, Task, Unsafe}

import java.time.LocalDateTime
import java.util.UUID

class BotPreferencePoolSpec extends AnyFlatSpec with Matchers {



  private def withPool[A](body: BotPreferencePool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-pref-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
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
      body(new BotPreferencePool(xa))
    } finally ds.close()
  }

  "BotPreferencePool" should "protect innate rows from learned overwrite and support dynamic flip" in withPool {
    pool =>
      val now = LocalDateTime.of(2026, 12, 3, 20, 0)
      TestSupport.runZio(
        pool.replaceInnate(
          List(("披萨", PreferenceTopicKey.of("披萨"), -80, 75, "人设", "披萨", None)),
          now,
        ),
      ) shouldBe 1
      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("披萨", valenceDelta = 12, engagementDelta = 5, reason = "想翻盘"),
          PreferenceSettings(),
          now = now.plusMinutes(1),
        ),
      ) shouldBe false

      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("香菜", valenceDelta = -40, engagementDelta = 40, reason = "一开始讨厌"),
          PreferenceSettings(),
          now = now,
        ),
      ) shouldBe true
      val first = TestSupport.runZio(pool.findByTopicKey("香菜")).get
      first.valence should be < 0

      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("香菜", valenceDelta = 12, engagementDelta = 5, reason = "后来觉得还行"),
          PreferenceSettings(),
          now = now.plusMinutes(2),
        ),
      ) shouldBe true
      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("香菜", valenceDelta = 12, engagementDelta = 5, reason = "有点真香"),
          PreferenceSettings(),
          now = now.plusMinutes(3),
        ),
      ) shouldBe true
      val later = TestSupport.runZio(pool.findByTopicKey("香菜")).get
      later.valence should be > first.valence
      later.reason shouldBe "有点真香"
  }

  it should "suppress learned and clear only learned" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 21, 0)
    TestSupport.runZio(pool.replaceInnate(List(("红茶", PreferenceTopicKey.of("红茶"), 70, 65, "人设", "红茶", None)), now))
    TestSupport.runZio(pool.upsertMaster("抹茶", 22, 45, "主人种草", List("抹茶"), None, now))
    TestSupport.runZio(
      pool.applyLearnedDelta(
        PreferenceDelta("炒股", valenceDelta = -5, engagementDelta = 5, reason = "无感"),
        PreferenceSettings(),
        now = now,
      ),
    )
    TestSupport.runZio(pool.suppressByTopic("炒股", 30, now)).map(_.topic) shouldBe Some("炒股")
    TestSupport.runZio(pool.suppressByTopic("红茶", 30, now)).map(_.origin) shouldBe Some(PreferenceOrigins.Innate)

    // 抑制期内防回流
    TestSupport.runZio(
      pool.applyLearnedDelta(
        PreferenceDelta("炒股", valenceDelta = 10, engagementDelta = 5, reason = "想写回"),
        PreferenceSettings(),
        now = now.plusDays(5),
      ),
    ) shouldBe false

    // 过期墓碑清理后才允许重学
    TestSupport.runZio(pool.expireOldSuppressions(now.plusDays(40))) shouldBe 1
    TestSupport.runZio(
      pool.applyLearnedDelta(
        PreferenceDelta("炒股", valenceDelta = 10, engagementDelta = 5, reason = "过期后重新提起"),
        PreferenceSettings(),
        now = now.plusDays(41),
      ),
    ) shouldBe true

    TestSupport.runZio(pool.clearLearned()) should be >= 1
    TestSupport.runZio(pool.listActive()).map(_.topic) should contain allOf ("红茶", "抹茶")
    TestSupport.runZio(pool.listActive()).map(_.topic) should not contain "炒股"
  }

  it should "decay idle learned rows, retire weak ones, trim over max, and safely upgrade on replaceInnate" in withPool {
    pool =>
      val t0 = LocalDateTime.of(2026, 10, 1, 10, 0)
      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("露营", valenceDelta = 6, engagementDelta = -10, reason = "轻度兴趣"),
          PreferenceSettings(),
          now = t0,
        ),
      )
      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("手工", valenceDelta = 12, engagementDelta = 10, reason = "较感兴趣"),
          PreferenceSettings(),
          now = t0.plusDays(1),
        ),
      )
      TestSupport.runZio(
        pool.applyLearnedDelta(
          PreferenceDelta("钓鱼", valenceDelta = 12, engagementDelta = 10, reason = "最近聊过"),
          PreferenceSettings(),
          now = t0.plusDays(45),
        ),
      )
      // 闲置 50 天：「露营」衰减后跌破阈值软退役，「手工」部分衰减，「钓鱼」未满闲置期不动
      val changed = TestSupport.runZio(pool.decayLearned(idleDays = 21, now = t0.plusDays(50)))
      changed shouldBe 2
      TestSupport.runZio(pool.findByTopicKey("露营")).get.status shouldBe PreferenceOrigins.StatusSuppressed
      TestSupport.runZio(pool.findByTopicKey("手工")).get.status shouldBe PreferenceOrigins.StatusActive
      TestSupport.runZio(pool.findByTopicKey("手工")).get.valence should be < 12

      // 超上限裁剪最冷条目
      TestSupport.runZio(pool.trimLearnedOverMax(maxLearned = 1)) shouldBe 1
      TestSupport.runZio(pool.listActive()).map(_.topic) shouldBe List("钓鱼")

      // replaceInnate 遇到已有同名 learned 行应升级而不撞唯一键
      TestSupport.runZio(
        pool.replaceInnate(
          List(("钓鱼", PreferenceTopicKey.of("钓鱼"), 70, 65, "人设：喜欢的事", "钓鱼", None)),
          t0.plusDays(51),
        ),
      ) shouldBe 1
      TestSupport.runZio(pool.findByTopicKey("钓鱼")).get.origin shouldBe PreferenceOrigins.Innate
  }
}
