package o.lartifa.jam.model.tasks

import better.files.File
import o.lartifa.jam.common.config.{JamConfig, SystemConfig}
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.common.util.BotMode
import o.lartifa.jam.model.tasks.GoASleep.goASleep
import o.lartifa.jam.plugins.JamPluginLoader
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.pool.{CronTaskPool, JamContext}
import zio.{Task, ZIO}

import scala.concurrent.ExecutionContext

import scala.collection.parallel.CollectionConverters.*
import scala.concurrent.Future

/**
 * 作息时间 - 睡眠
 *
 * Author: sinar
 * 2020/1/23 14:10
 */
class GoASleep(name: String) extends JamCronTask(name) {
  override def run(): Task[Unit] = {
    implicit val exec: ExecutionContext = CronTaskPool.cronTaskWaitingPool
    val period = SystemConfig.cleanUpMessagePeriod
    val cleanup: Task[Unit] =
      if (period != -1) {
        ZIO.logInfo(s"正在清理超过${period}天的消息记录...") *>
          FutureBridge(JamContext.messagePool.cleanUpMessage(period)).flatMap { count =>
            ZIO.logInfo(s"${count}条消息记录已清理")
          }
      } else ZIO.unit
    ZIO.attempt {
      MasterUtil.notifyMaster(JamConfig.config.forMaster.goodNight)
      goASleep()
    } *> ZIO.logInfo(s"${JamConfig.config.name}已经休眠") *> cleanup *>
      ZIO.logInfo("正在清理缓存文件夹...") *>
      ZIO.attempt {
        File(SystemConfig.tempDir).list.foreach { file =>
          if (file.isDirectory) file.clear() else file.delete()
        }
      }.catchAll(_ => ZIO.logWarning("缓存文件夹清理失败，某些文件可能被占用，清理任务将在下次睡眠后进行")) *>
      ZIO.logInfo("缓存文件夹清理完成...") *> FutureBridge {
      Future {
        JamPluginLoader.loadedComponents.afterSleepTasks.par.foreach(_.apply())
      }
    }
  }
}

object GoASleep {
  /**
   * 就寝
   */
  def goASleep(): Unit = {
    BotMode.switchToSleepMode()
  }
}
