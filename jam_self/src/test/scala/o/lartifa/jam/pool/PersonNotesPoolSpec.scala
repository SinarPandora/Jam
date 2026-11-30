package o.lartifa.jam.pool

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.util.UUID
import zio.blocks.sql.*

class PersonNotesPoolSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "PersonNotesPool" should "upsert and read back notes by senderId" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-person-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      run(xa.connect {
        sql"""
          CREATE TABLE person_notes (
            id BIGSERIAL PRIMARY KEY,
            sender_id BIGINT NOT NULL DEFAULT 0,
            note VARCHAR NOT NULL DEFAULT '',
            updated_at TIMESTAMP NOT NULL
          )
        """.update
      })
      run(xa.connect {
        sql"""
          CREATE UNIQUE INDEX person_notes_sender_id_uindex ON person_notes (sender_id)
        """.update
      })
      val pool = new PersonNotesPool(xa)
      run(pool.getNote(10001L)) shouldBe None
      run(pool.upsertNote(10001L, "  喜欢猫  "))
      run(pool.getNote(10001L)) shouldBe Some("喜欢猫")
      run(pool.upsertNote(10001L, "改成狗"))
      run(pool.getNote(10001L)) shouldBe Some("改成狗")
      run(pool.upsertNote(10001L, "   "))
      run(pool.getNote(10001L)) shouldBe None
    } finally ds.close()
  }
}
