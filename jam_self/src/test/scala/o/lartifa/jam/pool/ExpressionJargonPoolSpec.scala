package o.lartifa.jam.pool

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.util.UUID
import zio.blocks.sql.*

class ExpressionJargonPoolSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  // 旧黑话表 API 仍保留（不 DROP）；闲聊匹配已改走网感。这里顺带钉表读写仍可用。
  "ExpressionJargonPool" should "sample expression habits; jargon table API still writable" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-expr-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      run(xa.connect {
        sql"""
          CREATE TABLE chat_expressions (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT -1,
            situation VARCHAR NOT NULL DEFAULT '',
            style VARCHAR NOT NULL DEFAULT '',
            weight INT NOT NULL DEFAULT 1
          )
        """.update
      })
      run(xa.connect {
        sql"""
          CREATE TABLE jargon_terms (
            id BIGSERIAL PRIMARY KEY,
            chat_type VARCHAR NOT NULL DEFAULT '',
            chat_id BIGINT NOT NULL DEFAULT -1,
            term VARCHAR NOT NULL DEFAULT '',
            meaning VARCHAR NOT NULL DEFAULT '',
            weight INT NOT NULL DEFAULT 1
          )
        """.update
      })
      val pool = new ExpressionJargonPool(xa)
      val chat = ChatInfo(MessageType.GROUP, 100L)
      run(pool.addExpression(chat, "打招呼", "哈喽呀"))
      run(pool.addJargon(ExpressionJargonPool.Global, "绝绝子", "特别好"))
      val habits = run(pool.sampleExpressionHabits(chat, 2))
      habits should include("哈喽呀")
      val hints = run(pool.matchJargonHints(chat, Seq("今天绝绝子")))
      hints should include("特别好")
    } finally ds.close()
  }
}
