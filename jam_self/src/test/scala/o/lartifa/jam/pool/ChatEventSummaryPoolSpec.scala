package o.lartifa.jam.pool

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.util.UUID
import zio.blocks.sql.*

class ChatEventSummaryPoolSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "ChatEventSummaryPool" should "insert and read newest-first then format oldest-first" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-event-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      run(xa.connect {
        sql"""
          CREATE TABLE chat_event_summaries (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT 0,
            summary VARCHAR NOT NULL DEFAULT '',
            created_at TIMESTAMP NOT NULL
          )
        """.update
      })
      val pool = new ChatEventSummaryPool(xa)
      val chat = ChatInfo("group", 42L)
      run(pool.insertSummary(chat, "第一次约饭"))
      Thread.sleep(5)
      run(pool.insertSummary(chat, "改到周五"))
      val recent = run(pool.recentSummaries(chat, 2))
      recent.head shouldBe "改到周五"
      pool.formatForPrompt(recent) should include("1. 第一次约饭")
      pool.formatForPrompt(recent) should include("2. 改到周五")
    } finally ds.close()
  }

  it should "trim older summaries beyond retainMax" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-event-trim-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      run(xa.connect {
        sql"""
          CREATE TABLE chat_event_summaries (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT 0,
            summary VARCHAR NOT NULL DEFAULT '',
            created_at TIMESTAMP NOT NULL
          )
        """.update
      })
      val pool = new ChatEventSummaryPool(xa)
      val chat = ChatInfo("group", 7L)
      run(pool.insertSummary(chat, "a", retainMax = 2))
      Thread.sleep(5)
      run(pool.insertSummary(chat, "b", retainMax = 2))
      Thread.sleep(5)
      run(pool.insertSummary(chat, "c", retainMax = 2))
      val recent = run(pool.recentSummaries(chat, 10))
      recent shouldBe List("c", "b")
    } finally ds.close()
  }
}
