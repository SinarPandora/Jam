package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.tasks.JamCronTask
import o.lartifa.jam.pool.{BotSchedulePool, JamContext}
import zio.{Task, ZIO}

/**
 * 每分钟扫描到期日程并发送。
 */
class BotScheduleTicker extends JamCronTask(name = "LLM日程扫描") {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[BotScheduleTicker])

  override def run(): Task[Unit] =
    BotSchedulePool.shared.duePending().flatMap { rows =>
      ZIO.foreachDiscard(rows) { row =>
        val chat = ChatInfo(row.chatType, row.chatId)
        ZIO
          .attempt(chat.sendMsg(row.message))
          .flatMap { mid =>
            if (mid == -1L) ZIO.succeed(logger.warning(s"日程发送失败 id=${row.id} $chat"))
            else BotSchedulePool.shared.markDone(row.id)
          }
          .catchAll { err =>
            ZIO.succeed(logger.warning(s"日程处理失败 id=${row.id}: ${err.getMessage}"))
          }
      }
    }
}

object BotScheduleTicker {
  @volatile private var started: Boolean = false

  /** 幂等启动：每分钟整秒触发 */
  def ensureStarted(): Unit = this.synchronized {
    if (!started) {
      new BotScheduleTicker().setUp("0 * * * * ?")
      started = true
    }
  }
}
