package o.lartifa.jam.database

import com.typesafe.config.Config
import o.lartifa.jam.common.config.botConfigFile

/**
 * 从 bot.conf 的 databases 段读出 JDBC 连接参数。
 * 不再经过 Slick DatabaseConfig / profile。
 *
 * Author: sinar
 * 2026/12/10
 */
object DbSettings {

  /**
   * @param kind         `H2` 或 `PGSQL`（bot.conf `databases.use`）
   * @param jdbcUrl      JDBC URL
   * @param user         用户名
   * @param password     密码
   * @param driverClass  JDBC 驱动类名
   */
  final case class Settings(
    kind: String,
    jdbcUrl: String,
    user: String,
    password: String,
    driverClass: String,
  )

  lazy val current: Settings = {
    val root: Config = botConfigFile.getConfig("databases")
    root.getString("use") match {
      case "H2" =>
        val db = root.getConfig("H2.db")
        Settings(
          kind = "H2",
          jdbcUrl = db.getString("url"),
          user = stringOr(db, "user", "root"),
          password = stringOr(db, "password", ""),
          driverClass = driverOf(db, "org.h2.Driver"),
        )
      case "PGSQL" =>
        val db = root.getConfig("PGSQL.db")
        Settings(
          kind = "PGSQL",
          jdbcUrl = db.getString("url"),
          user = db.getString("user"),
          password = db.getString("password"),
          driverClass = driverOf(db, "org.postgresql.Driver"),
        )
      case other =>
        throw new IllegalArgumentException(s"不支持的数据库类型：$other")
    }
  }

  /** 新配置写 `driver`；旧 bot.conf 曾误写成 `dirver`，两种都认。 */
  private def driverOf(db: Config, fallback: String): String =
    if (db.hasPath("driver")) db.getString("driver")
    else if (db.hasPath("dirver")) db.getString("dirver")
    else fallback

  private def stringOr(db: Config, key: String, fallback: String): String =
    if (db.hasPath(key)) db.getString(key) else fallback
}
