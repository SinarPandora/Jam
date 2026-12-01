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

  private def setupPool(): (HikariDataSource, PersonNotesPool) = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-person-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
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
    run(xa.connect {
      sql"""
        CREATE TABLE person_note_facts (
          id BIGSERIAL PRIMARY KEY,
          sender_id BIGINT NOT NULL DEFAULT 0,
          content VARCHAR NOT NULL DEFAULT '',
          kind VARCHAR NOT NULL DEFAULT 'preference',
          source VARCHAR NOT NULL DEFAULT 'auto',
          last_confirmed_at TIMESTAMP NOT NULL,
          created_at TIMESTAMP NOT NULL,
          updated_at TIMESTAMP NOT NULL
        )
      """.update
    })
    run(xa.connect {
      sql"""
        CREATE TABLE person_note_suppressions (
          id BIGSERIAL PRIMARY KEY,
          sender_id BIGINT NOT NULL DEFAULT 0,
          needle VARCHAR NOT NULL DEFAULT '',
          created_at TIMESTAMP NOT NULL,
          expires_at TIMESTAMP NOT NULL
        )
      """.update
    })
    (ds, new PersonNotesPool(xa))
  }

  "PersonNotesPool" should "upsert master fact, list, and format for prompt" in {
    val (ds, pool) = setupPool()
    try {
      run(pool.getNote(10001L)) shouldBe None
      run(pool.addMasterFact(10001L, "喜欢猫"))
      val note = run(pool.getNote(10001L)).get
      note should include("喜欢猫")
      note should include("偏好")
      run(pool.addMasterFact(10001L, "称对方为⑨姐姐"))
      val facts = run(pool.listFacts(10001L))
      facts.map(_.content).toSet shouldBe Set("喜欢猫", "称对方为⑨姐姐")
      facts.exists(_.kind == "address") shouldBe true
    } finally ds.close()
  }

  it should "delete by keyword and write suppression" in {
    val (ds, pool) = setupPool()
    try {
      run(pool.addMasterFact(10002L, "晚上想吃小笼包"))
      run(pool.addMasterFact(10002L, "喜欢美式"))
      val deleted = run(pool.deleteByKeyword(10002L, "小笼包", suppressTtlMs = 60_000L))
      deleted shouldBe List("晚上想吃小笼包")
      val left = run(pool.listFacts(10002L)).map(_.content)
      left shouldBe List("喜欢美式")
      val needles = run(pool.activeSuppressNeedles(10002L))
      needles.exists(_.contains("小笼包")) shouldBe true
    } finally ds.close()
  }

  it should "migrate legacy blob into facts on first read" in {
    val (ds, pool) = setupPool()
    try {
      val conn = ds.getConnection()
      try {
        val ps = conn.prepareStatement(
          "INSERT INTO person_notes (sender_id, note, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)",
        )
        ps.setLong(1, 10003L)
        ps.setString(2, "喜欢红茶\n回来后想吃小笼包")
        ps.executeUpdate()
        ps.close()
      } finally conn.close()

      val note = run(pool.getNote(10003L)).get
      note should include("喜欢红茶")
      note should include("小笼包")
      run(pool.listFacts(10003L)).size shouldBe 2
    } finally ds.close()
  }

  it should "whole-delete all facts" in {
    val (ds, pool) = setupPool()
    try {
      run(pool.addMasterFact(10004L, "临时"))
      run(pool.deleteNote(10004L))
      run(pool.getNote(10004L)) shouldBe None
    } finally ds.close()
  }
}
