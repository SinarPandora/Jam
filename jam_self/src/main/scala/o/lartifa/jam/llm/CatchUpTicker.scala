package o.lartifa.jam.llm

import o.lartifa.jam.model.tasks.JamCronTask
import zio.{Task, ZIO}

/**
 * 每分钟看一次各群是否刚从离开回到看群，满 15 分钟就补看未读。
 */
class CatchUpTicker extends JamCronTask(name = "离开后补看未读") {
  override def run(): Task[Unit] =
    ChatFallbackService.shared.pollCatchUp().catchAll { err =>
      ZIO.logDebug(s"离开后补看扫描失败：${err.getMessage}")
    }
}

object CatchUpTicker {
  @volatile private var started: Boolean = false

  def ensureStarted(): Unit = this.synchronized {
    if (!started) {
      new CatchUpTicker().setUp("0 * * * * ?")
      started = true
    }
  }

  def markSleepStart(nowMs: Long = System.currentTimeMillis()): Unit =
    CatchUpAwayTracker.shared.markSleepStart(nowMs)

  def catchUpAfterWake(): Task[Unit] =
    ChatFallbackService.shared.catchUpAfterWake()
}
