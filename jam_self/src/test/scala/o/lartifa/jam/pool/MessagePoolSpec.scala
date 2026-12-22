package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.domain.{GroupMessage, PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.plugins.lambda.context.LambdaContext
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO

import java.sql.Timestamp
import java.time.{Instant, LocalDateTime}
import java.util.UUID
import scala.concurrent.ExecutionContext
import zio.blocks.sql.*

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

  private def groupMsg(
    groupId: Long,
    senderId: Long,
    text: String,
    msgId: Long = 100L,
    selfId: Long = 90001L,
  ): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = MessageType.GROUP,
      messageId = msgId,
      senderId = senderId,
      selfId = selfId,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_NORMAL),
      groupId = groupId,
      sender = SenderInfo(senderId, nickname = Some(s"成员$senderId")),
      outbound = noopOutbound,
    )

  it should "list recent human speakers in a group excluding bots, placeholders, stale rows, and other chats" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-msg-speakers-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
      val targetGroup = 7001L
      val otherGroup = 7002L
      val now = LocalDateTime.now()

      // 本群近期真人发言（含同一人发多条）
      TestSupport.runZio(pool.recordMessage(groupMsg(targetGroup, 101L, "早安", msgId = 1001L))).`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(groupMsg(targetGroup, 101L, "吃了吗", msgId = 1002L))).`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(groupMsg(targetGroup, 102L, "吃了", msgId = 1003L))).`shouldBe`(true)
      // 机器人自己发出的消息与占位行：不计入真人活跃
      TestSupport.runZio(pool.recordBotSaid(groupMsg(targetGroup, 90001L, "我也刚醒"), "我也刚醒", 1004L)).`shouldBe`(true)
      TestSupport.runZio(pool.recordAPlaceholder(groupMsg(targetGroup, 103L, "触发规则"), "已捕获并执行一次SSDL")).`shouldBe`(true)
      // 其他群与私聊：不混入目标群
      TestSupport.runZio(pool.recordMessage(groupMsg(otherGroup, 104L, "隔壁群聊天", msgId = 1005L))).`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(privateMsg("私聊", senderId = 105L))).`shouldBe`(true)
      // 超过 24 小时的本群历史消息：应排除
      val staleTime = now.minusHours(25)
      TestSupport.runZio(xa.connect {
        sql"""
          INSERT INTO message_records
            (message, message_id, message_type, message_sub_type, post_type,
             raw_message, self_id, sender_id, group_id, font, sender_name, timestamp)
          VALUES
            (${"昨天的消息"}, ${1006L}, ${MessageType.GROUP}, ${MessageType.SUB_TYPE_NORMAL}, ${"message"},
             ${"昨天的消息"}, ${90001L}, ${106L}, $targetGroup, ${0L}, ${"旧人"}, $staleTime)
        """.update
      })

      val speakers = TestSupport.runZio(pool.recentGroupHumanSpeakers(targetGroup, now.minusHours(24)))
      speakers.`shouldBe`(Set(101L, 102L))

      // LambdaContext 同步封装：当前群与非群聊行为
      val groupCtx = CommandExecuteContext(
        groupMsg(targetGroup, targetGroup, "STDL定时任务自动触发", msgId = -1L),
        null,
        pool,
        null,
        ExecutionContext.global,
        Timestamp.from(Instant.now),
      )
      val lambdaCtx = new LambdaContext(groupCtx)
      lambdaCtx.recentGroupHumanSpeakers(24).`shouldBe`(java.util.Set.of(101L, 102L))
      lambdaCtx.recentGroupHumanSpeakersForGroup(9999L, 24).isEmpty.`shouldBe`(true)

      val privateCtx = CommandExecuteContext(
        privateMsg("hello"),
        null,
        pool,
        null,
        ExecutionContext.global,
        Timestamp.from(Instant.now),
      )
      new LambdaContext(privateCtx).recentGroupHumanSpeakers(24).isEmpty.`shouldBe`(true)
    } finally {
      ds.close()
    }
  }

  it should "list group messages inside a time window and skip other chats and placeholders" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-msg-window-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
      val targetGroup = 8001L
      val now = LocalDateTime.now()
      TestSupport.runZio(pool.recordMessage(groupMsg(targetGroup, 201L, "五月回来记得带酱香饼给我呀", msgId = 2001L)))
        .`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(groupMsg(targetGroup, 202L, "机票改签", msgId = 2002L))).`shouldBe`(true)
      TestSupport.runZio(pool.recordAPlaceholder(groupMsg(targetGroup, 203L, "触发规则"), "已捕获并执行一次SSDL"))
        .`shouldBe`(true)
      TestSupport.runZio(pool.recordMessage(groupMsg(8002L, 204L, "隔壁群酱香饼", msgId = 2003L))).`shouldBe`(true)
      TestSupport.runZio(xa.connect {
        sql"""
          INSERT INTO message_records
            (message, message_id, message_type, message_sub_type, post_type,
             raw_message, self_id, sender_id, group_id, font, sender_name, timestamp)
          VALUES
            (${"昨天的酱香饼"}, ${2004L}, ${MessageType.GROUP}, ${MessageType.SUB_TYPE_NORMAL}, ${"message"},
             ${"昨天的酱香饼"}, ${90001L}, ${205L}, $targetGroup, ${0L}, ${"旧人"}, ${now.minusHours(25)})
        """.update
      })

      val rows = TestSupport.runZio(pool.listGroupInWindow(targetGroup, now.minusHours(1), now.plusMinutes(1)))
      rows.map(_.message) shouldBe Seq("五月回来记得带酱香饼给我呀", "机票改签")
    } finally {
      ds.close()
    }
  }
}
