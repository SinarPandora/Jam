package o.lartifa.jam.model.tasks

import better.files.File
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.common.config.{JamConfig, SystemConfig}
import o.lartifa.jam.common.util.{BotMode, MasterUtil}
import o.lartifa.jam.llm.LLMDreamService
import o.lartifa.jam.model.tasks.GoASleep.goASleep
import o.lartifa.jam.plugins.JamPluginLoader
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 作息时间 - 睡眠
 *
 * Author: sinar
 * 2020/1/23 14:10
 */
class GoASleep(name: String) extends JamCronTask(name) {
  override def run(): Task[Unit] = {
    val period = SystemConfig.cleanUpMessagePeriod
    val cleanup: Task[Unit] =
      if (period != -1) {
        ZIO.logInfo(s"正在清理超过${period}天的消息记录...") *>
          JamContext.messagePool.cleanUpMessage(period).flatMap { count =>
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
      }.orLogDefault("缓存文件夹清理失败，某些文件可能被占用，清理任务将在下次睡眠后进行", ()) *>
      ZIO.logInfo("缓存文件夹清理完成...") *>
      ZIO.attempt(o.lartifa.jam.llm.VisionImageCache.cleanup()).orLogDefault("看图缓存过期清理失败", ()) *>
      ZIO.foreachParDiscard(JamPluginLoader.loadedComponents.afterSleepTasks) { task =>
        ZIO.attempt(task.apply())
      } *>
      LLMDreamService.shared.runNightly().catchAllCause { cause =>
        val msg =
          cause.failureOption
            .orElse(cause.dieOption.collect { case t: Throwable => t })
            .map(_.getMessage)
            .getOrElse(cause.prettyPrint.take(200))
        ZIO.logWarning(s"夜间做梦整理失败：$msg")
      }
  }
}

object GoASleep {
  /**
   * 就寝
   */
  def goASleep(): Unit = {
    o.lartifa.jam.llm.CatchUpTicker.markSleepStart()
    BotMode.switchToSleepMode()
  }
}
