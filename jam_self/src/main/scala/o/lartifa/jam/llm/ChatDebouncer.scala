package o.lartifa.jam.llm

import zio.{Duration, Fiber, Task, UIO, ZIO}

import scala.collection.concurrent.TrieMap

/**
 * 按会话防抖：同 key 新任务会取消尚未执行的旧任务（照 MaiBot debounce 思路自写）。
 */
class ChatDebouncer {
  private val pending: TrieMap[String, Fiber.Runtime[Throwable, Unit]] = TrieMap.empty

  /**
   * @param key 会话键
   * @param delayMs 等待毫秒；≤0 时仍 fork 立即执行，不阻塞调用方
   */
  def schedule(key: String, delayMs: Long)(effect: Task[Unit]): Task[Unit] =
    for {
      _ <- cancel(key)
      fiber <- (
        (if (delayMs > 0) ZIO.sleep(Duration.fromMillis(delayMs)) else ZIO.unit) *> effect
      ).forkDaemon
      _ <- ZIO.succeed(pending.put(key, fiber))
      _ <- fiber.await
        .flatMap { _ =>
          ZIO.succeed {
            pending.get(key).foreach { current =>
              if (current eq fiber) pending.remove(key)
            }
          }
        }
        .forkDaemon
    } yield ()

  def cancel(key: String): UIO[Unit] =
    ZIO.succeed(pending.remove(key)).flatMap {
      case Some(fiber) => fiber.interrupt.unit
      case None        => ZIO.unit
    }

  def pendingCount: Int = pending.size
}

object ChatDebouncer {
  val shared: ChatDebouncer = new ChatDebouncer()
}
