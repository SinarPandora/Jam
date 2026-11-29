package o.lartifa.jam.model.tasks

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.common.util.BotMode
import o.lartifa.jam.model.tasks.WakeUp.wakeUp
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 作息时间 - 起床
 *
 * Author: sinar
 * 2020/1/23 14:07
 */
class WakeUp(name: String) extends JamCronTask(name) {
  override def run(): Task[Unit] = ZIO.attempt {
    MasterUtil.notifyMaster(JamConfig.config.forMaster.goodMorning)
    wakeUp()
  }
}

object WakeUp {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(WakeUp.getClass)

  /**
   * 起床
   */
  def wakeUp(): Unit = {
    BotMode.switchToWakeUpMode()
    logger.log(s"${JamConfig.config.name}已苏醒")
  }
}
