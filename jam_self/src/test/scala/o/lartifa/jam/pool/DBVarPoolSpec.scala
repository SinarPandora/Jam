package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.common.util.TimeUtil
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task}

import java.util.UUID
import java.util.concurrent.Executors
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}
import zio.blocks.sql.SqlDialect

/**
 * #43：DBVarPool 窄竖切——Blocks SQL 存储 + Task 接口（H2 + Hikari）。
 *
 * Docs: https://zioblocks.com/guides/sql-from-zio.md
 */
class DBVarPoolSpec extends AnyFlatSpec with Matchers {

  private implicit val ec: ExecutionContext =
    ExecutionContext.fromExecutorService(Executors.newCachedThreadPool())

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



  private def privateMsg(senderId: Long = 10001L): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = MessageType.PRIVATE,
      messageId = 1L,
      senderId = senderId,
      selfId = 90001L,
      time = 1L,
      message = "x",
      rawMessage = "x",
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_FRIEND),
      sender = SenderInfo(senderId),
      outbound = noopOutbound,
    )

  private def ctx(pool: DBVarPool, senderId: Long = 10001L): CommandExecuteContext =
    new CommandExecuteContext(
      privateMsg(senderId),
      pool,
      null,
      null,
      ec,
      TimeUtil.currentTimeStamp,
    )

  "DBVarPool" should "set get update delete via Blocks SQL" in {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-var-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;NON_KEYWORDS=VALUE,TYPE",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      // DDL 走 JDBC：sql"" 插值会把标识符引号弄成 ""type""
      val ddlConn = ds.getConnection
      try {
        ddlConn.createStatement().execute(
          """
            CREATE TABLE variables (
              id BIGSERIAL PRIMARY KEY,
              name VARCHAR NOT NULL DEFAULT '',
              chat_type VARCHAR NOT NULL DEFAULT '',
              chat_id BIGINT NOT NULL DEFAULT -1,
              value VARCHAR NOT NULL DEFAULT '',
              type VARCHAR NOT NULL DEFAULT 'TEXT',
              last_update_date TIMESTAMP NOT NULL
            )
          """,
        )
      } finally {
        ddlConn.close()
      }
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)

      val pool = new DBVarPool(xa)
      implicit val context: CommandExecuteContext = ctx(pool)

      TestSupport.runZio(pool.get("foo")).`shouldBe`(None)
      TestSupport.runZio(pool.updateOrElseSet("foo", "1")).`shouldBe`("1")
      TestSupport.runZio(pool.get("foo")).`shouldBe`(Some("1"))
      TestSupport.runZio(pool.update("foo", "2")).`shouldBe`("2")
      TestSupport.runZio(pool.getOrElseUpdate("foo", "9")).`shouldBe`("2")
      TestSupport.runZio(pool.getOrElseUpdate("bar", "9")).`shouldBe`("9")
      TestSupport.runZio(pool.updateOrElseUse("missing", "x")).`shouldBe`("x")
      TestSupport.runZio(pool.get("missing")).`shouldBe`(None)

      val listed = TestSupport.runZio(pool.listAll())
      listed.map(_.name).toSet.`shouldBe`(Set("foo", "bar"))
      listed.foreach(_.valueType.`shouldBe`("TEXT"))

      TestSupport.runZio(pool.delete("foo")).`shouldBe`(true)
      TestSupport.runZio(pool.get("foo")).`shouldBe`(None)

      TestSupport.runZio(pool.cleanAllInChat(privateMsg())).`shouldBe`(true)
      TestSupport.runZio(pool.listAllInChart(privateMsg())).`shouldBe`(Seq.empty)
    } finally {
      ds.close()
    }
  }
}