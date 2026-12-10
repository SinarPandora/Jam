package o.lartifa.jam.database

import zio.blocks.sql.zio.TransactorZIO

import javax.sql.DataSource
import zio.blocks.sql.SqlDialect

/**
 * #43 Blocks SQL 共用 Memory 建好的 Hikari 连接池（同一套 url/user/password）。
 * MessagePool / DBVarPool / 推送·图库·插件 共用；Flyway 也走同一池（见 Memory.init）。
 *
 * Docs: https://zioblocks.com/guides/connect-to-postgresql-with-a-connection-pool.md
 *       https://zioblocks.com/guides/sql-from-zio.md
 *
 * Author: sinar
 * 2026/11/30
 */
object BlocksSql {

  /** 与 Memory / Flyway 共用同一 DataSource，避免再开一套池。 */
  def sharedDataSource: DataSource = Memory.dataSource

  /**
   * H2（mode=PostgreSQL）与 PGSQL 都按 PostgreSQL 方言拼 SQL，
   * 与现网 Flyway 语句习惯一致。
   */
  lazy val sharedTransactor: TransactorZIO =
    TransactorZIO.fromDataSource(sharedDataSource, SqlDialect.PostgreSQL)
}
