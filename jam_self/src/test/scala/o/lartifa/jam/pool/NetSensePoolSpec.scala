package o.lartifa.jam.pool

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

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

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
      body(new NetSensePool(xa))
    } finally ds.close()
  }

  "NetSensePool" should "upsert taught terms and match by term or alias" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 42L)
    val now = LocalDateTime.of(2026, 12, 4, 22, 0)
    run(
      pool.upsert(
        chat,
        NetSenseDraft(
          term = "绝绝子",
          meaning = "特别好",
          aliases = List("绝了"),
          source = NetSenseSources.TaughtByUser,
          confidence = 3,
        ),
        now,
      ),
    )
    val found = run(pool.findByTerm(chat, "绝绝子")).get
    found.meaning shouldBe "特别好"
    found.source shouldBe NetSenseSources.TaughtByUser

    val byAlias = run(pool.matchHints(chat, Seq("今天绝了"), maxTerms = 4, now = now))
    byAlias.map(_.term) should contain("绝绝子")

    run(pool.updateMeaning(chat, "绝绝子", "超级好", Some(5), now.plusMinutes(1))) shouldBe true
    run(pool.findByTerm(chat, "绝绝子")).get.meaning shouldBe "超级好"
    run(pool.findByTerm(chat, "绝绝子")).get.confidence shouldBe 5
    run(pool.findByTerm(chat, "绝绝子")).get.source shouldBe NetSenseSources.Manual
  }

  it should "keep higher confidence on low-confidence nightly upsert" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 7L)
    val now = LocalDateTime.of(2026, 12, 4, 23, 0)
    run(
      pool.upsert(
        chat,
        NetSenseDraft("yyds", "永远的神", source = NetSenseSources.Manual, confidence = 4),
        now,
      ),
    )
    run(
      pool.upsert(
        chat,
        NetSenseDraft("yyds", "乱猜的释义", source = NetSenseSources.NightlyExtract, confidence = 2),
        now.plusHours(1),
      ),
    )
    val row = run(pool.findByTerm(chat, "yyds")).get
    row.meaning shouldBe "永远的神"
    row.confidence shouldBe 4
    row.source shouldBe NetSenseSources.Manual
  }

  it should "reject placeholder meanings and honor suppress against nightly rewrite" in withPool { pool =>
    val chat = ChatInfo(MessageType.GROUP, 8L)
    val now = LocalDateTime.of(2026, 12, 4, 23, 30)
    run(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", NetSenseMeaning.PendingPlaceholder, source = NetSenseSources.NightlyExtract),
        now,
      ),
    )
    run(pool.findByTerm(chat, "绝绝子")) shouldBe None

    run(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", "特别好", source = NetSenseSources.TaughtByUser, confidence = 3),
        now,
      ),
    )
    run(pool.deleteByTerm(chat, "绝绝子", suppressTtlDays = 30, now = now)) shouldBe true
    run(pool.matchHints(chat, Seq("绝绝子来了"), maxTerms = 4, now = now.plusMinutes(1))) shouldBe empty
    run(pool.listScopedOnly(chat, now = now.plusMinutes(1))) shouldBe empty

    run(
      pool.upsert(
        chat,
        NetSenseDraft("绝绝子", "夜间又猜回来", source = NetSenseSources.NightlyExtract, confidence = 2),
        now.plusDays(1),
      ),
    )
    run(pool.matchHints(chat, Seq("绝绝子"), maxTerms = 4, now = now.plusDays(1))) shouldBe empty

    run(pool.updateMeaning(chat, "绝绝子", "主人重写", Some(5), now.plusDays(2))) shouldBe true
    run(pool.matchHints(chat, Seq("绝绝子"), maxTerms = 4, now = now.plusDays(2))).map(_.meaning) should
      contain("主人重写")
  }
}
