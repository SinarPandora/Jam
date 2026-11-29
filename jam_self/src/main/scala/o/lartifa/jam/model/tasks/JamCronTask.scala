package o.lartifa.jam.model.tasks

import cc.moecraft.logger.format.AnsiColor
import cc.moecraft.logger.{HyLogger, LogLevel}
import cn.hutool.core.date.StopWatch
import cn.hutool.core.lang.UUID
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.tasks.JamCronTask.logger
import o.lartifa.jam.pool.JamContext
import zio.{Clock, Duration, Fiber, Task, UIO, ZIO}

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 定时任务：Hutool 只解析 cron，调度与执行在共享 Runtime 上 fork Fiber（#42）。
 *
 * Author: sinar
 * 2020/1/25 13:45
 */
abstract class JamCronTask(val name: String, val chatInfo: ChatInfo = ChatInfo.None, val id: String = UUID.randomUUID().toString(),
                           val onlyOnce: Boolean = false) {

  val isRunning: AtomicBoolean = new AtomicBoolean(false)
  private val scheduleFiber: AtomicReference[Fiber.Runtime[Nothing, Nothing]] = new AtomicReference(null)

  /**
   * 执行定时任务内容
   */
  def run(): Task[Unit]

  /**
   * 单次触发：上一轮未完成则跳过。
   */
  private def executeOnce: UIO[Unit] = {
    if (!isRunning.compareAndSet(false, true)) {
      ZIO.succeed(logger.log(s"任务：${name}正在运行，本次触发被跳过"))
    } else {
      val stopWatch = new StopWatch()
      stopWatch.start()
      logger.log(s"任务执行开始：定时任务名称：$name，聊天信息：$chatInfo，唯一 ID：$id")
      run()
        .catchAllCause { cause =>
          ZIO.succeed {
            val err: Option[Throwable] =
              cause.failureOption.orElse(cause.dieOption.collect { case t: Throwable => t })
            if (cause.isInterrupted) {
              MasterUtil.notifyAndLog(
                s"%s，任务执行被打断：定时任务名称：$name，聊天信息：$chatInfo，唯一 ID：$id",
                LogLevel.ERROR,
                err,
              )
            } else {
              val msg = err.map(_.getMessage).getOrElse(cause.prettyPrint)
              MasterUtil.notifyAndLog(
                s"任务执行出错：错误信息：$msg，定时任务名称：$name，聊天信息：$chatInfo，唯一 ID：$id",
                LogLevel.ERROR,
                err,
              )
            }
          }
        }
        .ensuring(ZIO.succeed {
          logger.log(s"任务执行结束：定时任务名称：$name，聊天信息：$chatInfo，唯一 ID：$id")
          stopWatch.stop()
          val cost = stopWatch.getTotalTimeSeconds
          if (cost < 1) logger.log(s"${AnsiColor.GREEN}任务 ID：$id 执行耗时：小于1s")
          else logger.log(s"${AnsiColor.GREEN}任务 ID：$id 执行耗时：${cost}s")
          postRun()
          isRunning.set(false)
        })
    }
  }

  private def loop(cron: String): ZIO[Any, Nothing, Nothing] = {
    val tick =
      for {
        now <- Clock.instant
        next <- ZIO.attempt(CronNextFire.after(cron, now)).orDie
        delay = java.time.Duration.between(now, next)
        safe = if (delay.isNegative || delay.isZero) java.time.Duration.ofMillis(1) else delay
        _ <- Clock.sleep(Duration.fromJava(safe))
        _ <- executeOnce.fork
      } yield ()
    tick.forever
  }

  /** 立即触发一次（SSDL「立刻执行」）；撞车仍 skip。 */
  def fireNow(): Unit =
    JamContext.forkDaemonZIO(executeOnce)

  /**
   * 完成后执行
   * 默认判断任务若只需执行一次，则在执行后自动取消任务
   */
  def postRun(): Unit = if (onlyOnce) this.cancel()

  /**
   * 设置并启动定时任务
   *
   * @param cron 定时表达式
   */
  @throws[ExecutionException]
  def setUp(cron: String): Unit = this.synchronized {
    if (scheduleFiber.get() != null) {
      throw ExecutionException(s"该任务已经被初始化过了并正在运行：定时任务名称：$name，聊天信息：$chatInfo，唯一 ID：$id")
    }
    CronNextFire.parse(cron)
    val fiber = JamContext.forkDaemonZIO(loop(cron))
    scheduleFiber.set(fiber)
    JamContext.cronTaskPool.get().add(this)
  }

  /**
   * 取消该定时任务：停下次调度并 interrupt 进行中的 Fiber
   *
   * @param removeFromTaskPool 是否从定时任务池中删除（默认是）
   */
  def cancel(removeFromTaskPool: Boolean = true): Unit = this.synchronized {
    val fiber = scheduleFiber.getAndSet(null)
    if (fiber != null) {
      JamContext.runZIO(fiber.interrupt)
    }
    if (removeFromTaskPool) {
      Option(JamContext.cronTaskPool.get()).foreach(_.remove(this))
    }
    isRunning.set(false)
  }
}

object JamCronTask {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(JamCronTask.getClass)
}
