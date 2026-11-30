package o.lartifa.jam.pool

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.util.UUID
import zio.blocks.sql.*

class SemanticEmojiPoolSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "SemanticEmojiPool" should "pick CQ image for matched keyword" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-emoji-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      run(xa.connect {
        sql"""
          CREATE TABLE emoji_semantics (
            id BIGSERIAL PRIMARY KEY,
            keyword VARCHAR NOT NULL DEFAULT '',
            payload VARCHAR NOT NULL DEFAULT '',
            weight INT NOT NULL DEFAULT 1
          )
        """.update
      })
      val pool = new SemanticEmojiPool(xa)
      run(pool.add("开心", "https://example.com/happy.gif"))
      val picked = run(pool.pickForText("今天很开心呀"))
      picked.isDefined shouldBe true
      picked.get should include("[CQ:image")
      picked.get should include("happy.gif")
      run(pool.pickForText("没词")) shouldBe None
    } finally ds.close()
  }
}
