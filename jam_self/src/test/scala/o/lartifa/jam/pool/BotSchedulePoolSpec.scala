package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.time.LocalDateTime
import java.util.UUID
import zio.blocks.sql.*

class BotSchedulePoolSpec extends AnyFlatSpec with Matchers {



  "BotSchedulePool" should "schedule due items and mark done" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-sched-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      TestSupport.runZio(xa.connect {
        sql"""
          CREATE TABLE bot_schedules (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT -1,
            due_at TIMESTAMP NOT NULL,
            message VARCHAR NOT NULL DEFAULT '',
            status VARCHAR NOT NULL DEFAULT 'pending',
            created_at TIMESTAMP NOT NULL
          )
        """.update
      })
      val pool = new BotSchedulePool(xa)
      val chat = ChatInfo(MessageType.PRIVATE, 42L)
      val past = LocalDateTime.now().minusMinutes(1)
      val id = TestSupport.runZio(pool.schedule(chat, past, "该喝水了"))
      id should be > 0L
      TestSupport.runZio(pool.listPending(chat)).map(_.id) should contain(id)
      val due = TestSupport.runZio(pool.duePending())
      due.map(_.id) should contain(id)
      TestSupport.runZio(pool.markDone(id))
      TestSupport.runZio(pool.duePending()).map(_.id) should not contain id
      TestSupport.runZio(pool.listPending(chat)).map(_.id) should not contain id
    } finally ds.close()
  }
}
