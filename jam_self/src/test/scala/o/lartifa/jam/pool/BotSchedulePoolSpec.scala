package o.lartifa.jam.pool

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

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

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
      run(xa.connect {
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
      val id = run(pool.schedule(chat, past, "该喝水了"))
      id should be > 0L
      run(pool.listPending(chat)).map(_.id) should contain(id)
      val due = run(pool.duePending())
      due.map(_.id) should contain(id)
      run(pool.markDone(id))
      run(pool.duePending()).map(_.id) should not contain id
      run(pool.listPending(chat)).map(_.id) should not contain id
    } finally ds.close()
  }
}
