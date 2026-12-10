package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe}

import java.time.LocalDateTime
import java.util.UUID
import zio.blocks.sql.*

class ChatTopicCardPoolSpec extends AnyFlatSpec with Matchers {



  private def withPool[A](body: ChatTopicCardPool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-topic-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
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
            started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            last_active_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
          )
        """.update
      })
      body(new ChatTopicCardPool(xa))
    } finally ds.close()
  }

  "ChatTopicCardPool" should "insert, update, list by time range and clear per chat" in withPool { pool =>
    val chat = ChatInfo("group", 42L)
    val other = ChatInfo("group", 99L)
    val noon = LocalDateTime.of(2026, 12, 2, 12, 0)
    val id1 = TestSupport.runZio(
      pool.insertCard(
        chat = chat,
        title = "绝区零",
        summary = "大家在聊新图",
        participants = "甲、乙",
        messageCount = 3,
        firstMsgId = 1L,
        lastMsgId = 3L,
        embeddingLiteral = None,
        startedAt = noon.minusMinutes(30),
        lastActiveAt = noon,
      ),
    )
    id1 should be > 0L

    val idOther = TestSupport.runZio(
      pool.insertCard(
        chat = other,
        title = "别群话题",
        summary = "不该串过来",
        participants = "丙",
        messageCount = 1,
        firstMsgId = 10L,
        lastMsgId = 10L,
        embeddingLiteral = None,
        startedAt = noon,
        lastActiveAt = noon,
      ),
    )
    idOther should be > 0L

    TestSupport.runZio(
      pool.updateCard(
        chat = chat,
        id = id1,
        title = "绝区零新图",
        summary = "更新后的摘要",
        participants = "甲、乙、丙",
        messageCount = 5,
        lastMsgId = 5L,
        embeddingLiteral = None,
        lastActiveAt = noon.plusMinutes(10),
      ),
    ) shouldBe true

    val ranged = TestSupport.runZio(
      pool.listByTimeRange(
        chat,
        start = LocalDateTime.of(2026, 12, 2, 11, 0),
        end = LocalDateTime.of(2026, 12, 2, 14, 30),
        limit = 10,
      ),
    )
    ranged.map(_.title) shouldBe Seq("绝区零新图")
    ranged.head.summary shouldBe "更新后的摘要"

    val latest = TestSupport.runZio(pool.listLatest(chat, 5))
    latest.map(_.id) shouldBe Seq(id1)

    TestSupport.runZio(pool.deleteById(other, id1)) shouldBe false
    TestSupport.runZio(pool.deleteById(chat, id1)) shouldBe true
    TestSupport.runZio(pool.listLatest(chat, 5)) shouldBe empty

    TestSupport.runZio(
      pool.insertCard(
        chat = chat,
        title = "拔电源",
        summary = "玩笑",
        participants = "甲",
        messageCount = 1,
        firstMsgId = 20L,
        lastMsgId = 20L,
        embeddingLiteral = None,
        startedAt = noon,
        lastActiveAt = noon,
      ),
    )
    TestSupport.runZio(pool.clearChat(chat)) should be > 0
    TestSupport.runZio(pool.listLatest(chat, 5)) shouldBe empty
    TestSupport.runZio(pool.listLatest(other, 5)).map(_.title) shouldBe Seq("别群话题")
  }

  it should "list recent cards for merge by last_active_at" in withPool { pool =>
    val chat = ChatInfo("group", 7L)
    val now = LocalDateTime.of(2026, 12, 2, 16, 0)
    TestSupport.runZio(
      pool.insertCard(
        chat = chat,
        title = "旧卡",
        summary = "很久以前",
        participants = "甲",
        messageCount = 1,
        firstMsgId = 1L,
        lastMsgId = 1L,
        embeddingLiteral = None,
        startedAt = now.minusHours(5),
        lastActiveAt = now.minusHours(5),
      ),
    )
    TestSupport.runZio(
      pool.insertCard(
        chat = chat,
        title = "新卡",
        summary = "刚聊的",
        participants = "乙",
        messageCount = 2,
        firstMsgId = 2L,
        lastMsgId = 3L,
        embeddingLiteral = None,
        startedAt = now.minusMinutes(20),
        lastActiveAt = now.minusMinutes(5),
      ),
    )
    val recent = TestSupport.runZio(pool.listRecentForMerge(chat, now.minusHours(2), 6))
    recent.map(_.title) shouldBe Seq("新卡")
  }
}
