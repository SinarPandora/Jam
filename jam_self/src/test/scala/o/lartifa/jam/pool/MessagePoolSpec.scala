package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO

import java.util.UUID
import zio.blocks.sql.*
import _root_.zio.{Runtime, Task, Unsafe}

/**
 * #43：MessagePool 经 Blocks SQL 读写 message_records（H2 内存库 + Hikari，对齐生产 fromDataSource）。
 *
 * Docs: https://zioblocks.com/guides/sql-from-zio.md
 */
class MessagePoolSpec extends AnyFlatSpec with Matchers {

  private val noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String = "",
    ): Unit = ()
  }



  private def privateMsg(
    text: String,
    senderId: Long = 10001L,
    nickname: String = "冒烟用户",
  ): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = MessageType.PRIVATE,
      messageId = 42L,
      senderId = senderId,
      selfId = 90001L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_FRIEND),
      sender = SenderInfo(senderId, nickname = Some(nickname)),
      outbound = noopOutbound,
    )

  "MessagePool" should "insert and read back private messages via Blocks SQL" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-msg-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      TestSupport.runZio(xa.connect {
        sql"""
          CREATE TABLE message_records (
            id BIGSERIAL PRIMARY KEY,
            message VARCHAR NOT NULL DEFAULT '',
            message_id BIGINT NOT NULL DEFAULT 0,
            message_type VARCHAR NOT NULL DEFAULT '',
            message_sub_type VARCHAR NOT NULL DEFAULT '',
            post_type VARCHAR NOT NULL DEFAULT '',
            raw_message VARCHAR NOT NULL DEFAULT '',
            self_id BIGINT NOT NULL DEFAULT 0,
            sender_id BIGINT NOT NULL DEFAULT 0,
            group_id BIGINT NOT NULL DEFAULT -1,
            font BIGINT NOT NULL DEFAULT 0,
            sender_name VARCHAR NOT NULL DEFAULT '',
            timestamp TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
          )
        """.update
      })

      val pool = new MessagePool(xa)
      TestSupport.runZio(pool.recordMessage(privateMsg("你好"))).`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(privateMsg("复读"))).`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(privateMsg("复读"))).`shouldBe`(true)

      val lastTwo = TestSupport.runZio(pool.lasts(privateMsg("x"), 2, 1))
      lastTwo.size.`shouldBe`(2)
      lastTwo.map(_.message).`shouldBe`(Seq("复读", "复读"))
      lastTwo.foreach(_.senderName.`shouldBe`("冒烟用户"))
      TestSupport.runZio(pool.isRepeat(privateMsg("x"))).`shouldBe`(true)

      TestSupport.runZio(pool.recordBotSaid(privateMsg("x"), "断两个月了那还能补上吗", 1679429553L)).`shouldBe`(true)
      val found = TestSupport.runZio(pool.findByMessageId(1679429553L))
      found.map(_.message).`shouldBe`(Some("断两个月了那还能补上吗"))
      found.map(_.messageId).`shouldBe`(Some(1679429553L))
    } finally {
      ds.close()
    }
  }
}
