package o.lartifa.jam.database

import o.lartifa.jam.database.Memory.database
import slick.jdbc.hikaricp.HikariCPJdbcDataSource
import zio.blocks.sql.zio.TransactorZIO

import javax.sql.DataSource
import zio.blocks.sql.SqlDialect

/**
 * #43 Blocks SQL 共用 Slick Hikari 连接池（同 url/user/password）。
 * MessagePool / DBVarPool / 推送·图库·插件 共用；Flyway 仍独立建连，本对象不替代迁移。
 *
 * Docs: https://zioblocks.com/guides/connect-to-postgresql-with-a-connection-pool.md
 *       https://zioblocks.com/guides/sql-from-zio.md
 *
 * Author: sinar
 * 2026/11/30
 */
object BlocksSql {

  /** 取出 Slick 已建好的 Hikari DataSource，避免再开一套池。 */
  def sharedDataSource: DataSource =
    database.db.source match {
      case hikari: HikariCPJdbcDataSource => hikari.ds
      case other =>
        throw new IllegalStateException(
          s"记忆库连接池须为 HikariCP，实际为 ${other.getClass.getName}",
        )
    }

  /**
   * H2（mode=PostgreSQL）与 PGSQL 都按 PostgreSQL 方言拼 SQL，
   * 与现网 Flyway / Slick 语句习惯一致。
   */
  lazy val sharedTransactor: TransactorZIO =
    TransactorZIO.fromDataSource(sharedDataSource, SqlDialect.PostgreSQL)
}
