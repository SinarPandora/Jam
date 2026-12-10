package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.llm.memory.net_sense.{NetSenseDraft, NetSenseMeaning, NetSenseSources}
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.time.LocalDateTime
import java.util.UUID
import zio.blocks.sql.*

class NetSensePoolSpec extends AnyFlatSpec with Matchers {



  private def withPool[A](body: NetSensePool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-netsense-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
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
            |  meaning TEXT DEFAULT '' NOT NULL,
            |  usage_hint TEXT DEFAULT '' NOT NULL,
            |  related_terms TEXT DEFAULT '' NOT NULL,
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
      body(new NetSensePool(xa))
    } finally ds.close()
  }

  "NetSensePool" should "upsert taught terms and match by term, alias, or related term in priority order" in withPool {
    pool =>
      val chat = ChatInfo(MessageType.GROUP, 42L)
      val now = LocalDateTime.of(2026, 12, 4, 22, 0)
      TestSupport.runZio(
        pool.upsert(
          chat,
          NetSenseDraft(
            term = "极速暗器",
            meaning = "九姐姐用 mac 打计算器 jisuanqi 被拆成 ji su an qi 打出的错字梗，" +
              "后来全群都用这个词指代拼音离谱拆字打出来的错词，长度超过两百字也不会被截断掉的完整典故说明。",
            aliases = List("急诉暗器"),
            usageHint = "笔误时自嘲，如：在内部火影通道使用极速暗器",
            relatedTerms = List("内部火影通道", "jisuanqi"),
            source = NetSenseSources.TaughtByUser,
            confidence = 3,
          ),
          now,
        ),
      )
      TestSupport.runZio(
        pool.upsert(
          chat,
          NetSenseDraft(
            term = "内部火影通道",
            meaning = "群里的老接头黑话",
            source = NetSenseSources.Manual,
            confidence = 4,
          ),
          now.plusSeconds(1),
        ),
      )

      val found = TestSupport.runZio(pool.findByTerm(chat, "极速暗器")).get
      found.meaning should include("ji su an qi")
      found.usageHint should include("内部火影通道")
      found.relatedTerms should include("内部火影通道")

      val byAlias = TestSupport.runZio(pool.matchHints(chat, Seq("刚才打出急诉暗器"), maxTerms = 4, now = now))
      byAlias.map(_.term) should contain("极速暗器")

      val prioritized =
        TestSupport.runZio(pool.matchHints(chat, Seq("走内部火影通道"), maxTerms = 1, now = now))
      prioritized.map(_.term) shouldBe List("内部火影通道")

      val withRelated =
        TestSupport.runZio(pool.matchHints(chat, Seq("走内部火影通道"), maxTerms = 4, now = now))
      withRelated.map(_.term) shouldBe List("内部火影通道", "极速暗器")

      TestSupport.runZio(pool.updateMeaning(chat, "极速暗器", "超级暗器", Some(5), now.plusMinutes(1))) shouldBe true
      val updated = TestSupport.runZio(pool.findByTerm(chat, "极速暗器")).get
      updated.meaning shouldBe "超级暗器"
      updated.confidence shouldBe 5
      updated.source shouldBe NetSenseSources.Manual
  }

  it should "keep higher confidence on low-confidence nightly upsert" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 7L)
    val now = LocalDateTime.of(2026, 12, 4, 23, 0)
    TestSupport.runZio(
      pool.upsert(
        chat,
        NetSenseDraft(
          "yyds",
          "永远的神",
          usageHint = "夸人厉害时用",
          source = NetSenseSources.Manual,
          confidence = 4,
        ),
        now,
      ),
    )
    TestSupport.runZio(
      pool.upsert(
        chat,
        NetSenseDraft(
          "yyds",
          "乱猜的释义",
          relatedTerms = List("神操作"),
          source = NetSenseSources.NightlyExtract,
          confidence = 2,
        ),
        now.plusHours(1),
      ),
    )
    val row = TestSupport.runZio(pool.findByTerm(chat, "yyds")).get
    row.meaning shouldBe "永远的神"
    row.usageHint shouldBe "夸人厉害时用"
    row.relatedTerms should include("神操作")
    row.confidence shouldBe 4
    row.source shouldBe NetSenseSources.Manual
  }

  it should "reject placeholder meanings and honor suppress against nightly rewrite" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 8L)
    val now = LocalDateTime.of(2026, 12, 4, 23, 30)
    TestSupport.runZio(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", NetSenseMeaning.PendingPlaceholder, source = NetSenseSources.NightlyExtract),
        now,
      ),
    )
    TestSupport.runZio(pool.findByTerm(chat, "绝绝子")) shouldBe None

    TestSupport.runZio(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", "特别好", source = NetSenseSources.TaughtByUser, confidence = 3),
        now,
      ),
    )
    TestSupport.runZio(pool.deleteByTerm(chat, "绝绝子", suppressTtlDays = 30, now = now)) shouldBe true
    TestSupport.runZio(pool.matchHints(chat, Seq("绝绝子来了"), maxTerms = 4, now = now.plusMinutes(1))) shouldBe empty
    TestSupport.runZio(pool.listScopedOnly(chat, now = now.plusMinutes(1))) shouldBe empty

    TestSupport.runZio(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", "夜间又猜回来", source = NetSenseSources.NightlyExtract, confidence = 2),
        now.plusDays(1),
      ),
    )
    TestSupport.runZio(pool.matchHints(chat, Seq("绝绝子"), maxTerms = 4, now = now.plusDays(1))) shouldBe empty

    TestSupport.runZio(pool.updateMeaning(chat, "绝绝子", "主人重写", Some(5), now.plusDays(2))) shouldBe true
    TestSupport.runZio(pool.matchHints(chat, Seq("绝绝子"), maxTerms = 4, now = now.plusDays(2))).map(_.meaning) should
      contain("主人重写")
  }

  it should "prune expired suppressions and stale low-confidence auto terms while keeping manual, legacy, and recently hit terms" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 9L)
    val now = LocalDateTime.of(2026, 12, 5, 2, 0)

    // 1. 已被删除且 30 天抑制期刚过 -> 彻底物理删除，防止过期复活
    TestSupport.runZio(pool.upsert(chat, NetSenseDraft("过期梗", "曾经删掉的梗", source = NetSenseSources.NightlyExtract, confidence = 2), now.minusDays(40)))
    TestSupport.runZio(pool.deleteByTerm(chat, "过期梗", suppressTtlDays = 30, now = now.minusDays(35))) shouldBe true

    // 2. 低可信度夜间词，40 天未命中 -> 清理
    TestSupport.runZio(pool.upsert(chat, NetSenseDraft("冷门词", "夜间乱猜的旧词", source = NetSenseSources.NightlyExtract, confidence = 2), now.minusDays(40)))

    // 3. 低可信度夜间词，40 天前写入但 5 天前被命中续命 -> 保留
    TestSupport.runZio(pool.upsert(chat, NetSenseDraft("常用词", "经常用到的黑话", source = NetSenseSources.NightlyExtract, confidence = 2), now.minusDays(40)))
    val hitRow = TestSupport.runZio(pool.findByTerm(chat, "常用词")).get
    TestSupport.runZio(pool.bumpHit(hitRow.id, now.minusDays(5)))

    // 4. 主人手工录入词条，哪怕 100 天未命中 -> 永不清
    TestSupport.runZio(pool.upsert(chat, NetSenseDraft("手动词", "主人钦定黑话", source = NetSenseSources.Manual, confidence = 4), now.minusDays(100)))

    // 5. 群友教的词（conf=3）如果 70 天 0 命中 -> 也清理
    TestSupport.runZio(pool.upsert(chat, NetSenseDraft("零命中教梗", "教过但没人用", source = NetSenseSources.TaughtByUser, confidence = 3), now.minusDays(70)))

    val (expired, stale) = TestSupport.runZio(pool.pruneStaleAndExpired(staleIdleDays = 30, staleMaxConfidence = 2, now = now))
    expired shouldBe 1
    stale shouldBe 2

    TestSupport.runZio(pool.findByTerm(chat, "过期梗")) shouldBe None
    TestSupport.runZio(pool.findByTerm(chat, "冷门词")) shouldBe None
    TestSupport.runZio(pool.findByTerm(chat, "零命中教梗")) shouldBe None
    TestSupport.runZio(pool.findByTerm(chat, "常用词")).map(_.hitCount) shouldBe Some(1)
    TestSupport.runZio(pool.findByTerm(chat, "手动词")) shouldBe defined
  }
}
