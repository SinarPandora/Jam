package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.llm.PgVectorLiteral
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.sql.DriverManager
import java.util.UUID
import zio.blocks.sql.*

/**
 * 需要本机 PostgreSQL + pgvector（Postgres.app）。连不上则整例忽略。
 */
class PgVectorRecallSpec extends AnyFlatSpec with Matchers {

  private val pgUrl = sys.env.getOrElse("JAM_TEST_PG_URL", "jdbc:postgresql://localhost:5432/postgres")
  private val pgUser = sys.env.getOrElse("JAM_TEST_PG_USER", System.getProperty("user.name", "postgres"))
  private val pgPass = sys.env.getOrElse("JAM_TEST_PG_PASSWORD", "")



  private def withPgvector[A](body: TransactorZIO => A): Option[A] = {
    try {
      Class.forName("org.postgresql.Driver")
      val probe = DriverManager.getConnection(pgUrl, pgUser, pgPass)
      try {
        val st = probe.createStatement()
        st.execute("CREATE EXTENSION IF NOT EXISTS vector")
        st.close()
      } finally probe.close()
    } catch {
      case _: Throwable => return None
    }
    val dbName = s"jam_vec_${UUID.randomUUID().toString.replace("-", "").take(12)}"
    val admin = DriverManager.getConnection(pgUrl, pgUser, pgPass)
    try {
      admin.createStatement().execute(s"CREATE DATABASE $dbName")
    } finally admin.close()
    val dbUrl = pgUrl.replaceAll("/[^/]+$", s"/$dbName")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(dbUrl)
    cfg.setUsername(pgUser)
    cfg.setPassword(pgPass)
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      TestSupport.runZio(xa.connect(sql"""CREATE EXTENSION IF NOT EXISTS vector""".update))
      TestSupport.runZio(xa.connect {
        sql"""
          CREATE TABLE chat_expressions (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT -1,
            situation VARCHAR NOT NULL DEFAULT '',
            style VARCHAR NOT NULL DEFAULT '',
            weight INT NOT NULL DEFAULT 1,
            embedding vector
          )
        """.update
      })
      TestSupport.runZio(xa.connect {
        sql"""
          CREATE TABLE emoji_semantics (
            id BIGSERIAL PRIMARY KEY,
            keyword VARCHAR NOT NULL DEFAULT '',
            payload VARCHAR NOT NULL DEFAULT '',
            weight INT NOT NULL DEFAULT 1,
            embedding vector
          )
        """.update
      })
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
            embedding vector,
            started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            last_active_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
          )
        """.update
      })
      Some(body(xa))
    } finally {
      ds.close()
      val drop = DriverManager.getConnection(pgUrl, pgUser, pgPass)
      try drop.createStatement().execute(s"DROP DATABASE IF EXISTS $dbName")
      finally drop.close()
    }
  }

  "pgvector recall" should "rank nearer expression / emoji / topic_card first" in {
    val result = withPgvector { xa =>
      val expr = new ExpressionJargonPool(xa)
      val emoji = new SemanticEmojiPool(xa)
      val topics = new ChatTopicCardPool(xa)
      val chat = ChatInfo(MessageType.GROUP, 1L)
      val near = PgVectorLiteral.fromFloats(Array(1f, 0f, 0f))
      val far = PgVectorLiteral.fromFloats(Array(0f, 1f, 0f))
      val query = PgVectorLiteral.fromFloats(Array(0.99f, 0.01f, 0f))
      val now = java.time.LocalDateTime.now()
      TestSupport.runZio(expr.addExpression(chat, "高兴", "耶", 1, Some(near)))
      TestSupport.runZio(expr.addExpression(chat, "难过", "呜", 1, Some(far)))
      TestSupport.runZio(emoji.add("开心", "https://example.com/happy.gif", 1, Some(near)))
      TestSupport.runZio(emoji.add("哭", "https://example.com/sad.gif", 1, Some(far)))
      TestSupport.runZio(topics.insertCard(chat, "绝区零", "大家在聊新图", "甲", 3, 1L, 3L, Some(near), now, now))
      TestSupport.runZio(topics.insertCard(chat, "做饭", "番茄炒蛋", "乙", 2, 4L, 5L, Some(far), now, now))
      val habits = TestSupport.runZio(expr.sampleExpressionHabitsByVector(chat, query, 1, 0.5))
      val picked = TestSupport.runZio(emoji.pickByVector(query, 0.5))
      val topicHits = TestSupport.runZio(topics.recallByVector(chat, query, 5, 0.5))
      (habits, picked, topicHits)
    }
    assume(result.isDefined, "本机无 PostgreSQL/pgvector，跳过")
    val (habits, picked, topicHits) = result.get
    habits should include("耶")
    habits should not include "呜"
    picked.isDefined shouldBe true
    picked.get should include("happy.gif")
    topicHits.map(_.title) shouldBe Seq("绝区零")
  }
}
