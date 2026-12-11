package o.lartifa.jam.common.util

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.onebot.protocol.api.BotApi
import o.lartifa.jam.pool.JamContext
import zio.{Cause, LogLevel, ZIO}

/**
 * 监护人工具
 *
 * Author: sinar
 * 2020/1/23 14:31
 */
object MasterUtil {
  protected lazy val httpApi: BotApi = JamContext.apiClient

  /**
   * 通知监护人
   * 可以在消息里使用 %s 获取对管理者的称呼
   *
   * @param message 信息
   */
  def notifyMaster(message: String): Unit = {
    JamConfig.config.forMaster.masterList.foreach(qid =>
      httpApi.sendPrivateMsg(qid, message.format(JamConfig.config.forMaster.name))
    )
  }

  /**
   * 通知并输出 log
   * 可以在消息里使用 %s 获取对管理者的称呼
   *
   * @param message  信息
   * @param logLevel log 等级
   * @param error    错误内容
   */
  def notifyAndLog(message: String, logLevel: LogLevel = LogLevel.Info, error: Option[Throwable] = None): Unit = {
    JamConfig.config.forMaster.masterList.foreach(qid =>
      httpApi.sendPrivateMsg(qid, message.format(JamConfig.config.forMaster.name))
    )
    JamContext.runZIO(logEffect(message, logLevel, error))
  }

  /**
   * 通知并输出堆栈日志
   *
   * @param message 信息
   * @param e       错误
   */
  def notifyAndLogError(message: String, e: Throwable): Unit = {
    JamConfig.config.forMaster.masterList.foreach(qid =>
      httpApi.sendPrivateMsg(qid, message.format(JamConfig.config.forMaster.name))
    )
    JamContext.runZIO(ZIO.logErrorCause(message, Cause.fail(e)))
  }

  private def logEffect(message: String, logLevel: LogLevel, error: Option[Throwable]): ZIO[Any, Nothing, Unit] =
    (logLevel, error) match {
      case (LogLevel.Error, Some(e)) => ZIO.logErrorCause(message, Cause.fail(e))
      case (LogLevel.Error, None)    => ZIO.logError(message)
      case (LogLevel.Warning, _)     => ZIO.logWarning(message)
      case _                         => ZIO.logInfo(message)
    }
}
