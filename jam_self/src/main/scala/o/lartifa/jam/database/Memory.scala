package o.lartifa.jam.database

import cc.moecraft.logger.HyLogger
import cc.moecraft.logger.format.AnsiColor
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.pool.JamContext
import org.flywaydb.core.Flyway

/**
 * Author: sinar
 * 2019/10/12 22:25
 */
object Memory {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(Memory.getClass)

  /**
   * 业务查询与 Flyway 迁库共用这一套 Hikari。
   * 不另开第二池，避免生产连接被两套池耗尽。
   */
  lazy val dataSource: HikariDataSource = {
    val settings = DbSettings.current
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(settings.jdbcUrl)
    cfg.setUsername(settings.user)
    cfg.setPassword(settings.password)
    cfg.setDriverClassName(settings.driverClass)
    cfg.setPoolName(s"jam-memory-${settings.kind}")
    new HikariDataSource(cfg)
  }

  /**
   * 记忆初始化（Flyway 迁到最新版本）
   */
  def init(repair: Boolean): Unit = {
    logger.log(s"${AnsiColor.YELLOW}正在构建${JamConfig.config.name}的记忆...")
    // 与 BlocksSql 共用 Memory.dataSource，不按 url/user/password 再开短命池
    val flyway = Flyway.configure().dataSource(dataSource).load()
    logger.log(s"${AnsiColor.YELLOW}记忆恢复中...")
    if (repair) flyway.repair()
    flyway.migrate()
    logger.log(s"${AnsiColor.GREEN}记忆构建完成")
  }
}
