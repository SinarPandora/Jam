package o.lartifa.jam.onebot

import zio.*
import zio.http.Client

/**
 * 进程内唯一共享 ZIO [[Runtime]]（#40）。
 * `one_bot_runtime` 内可直接调用；`jam_self` 经 [[o.lartifa.jam.pool.JamContext]] 出口，勿另建 Runtime。
 *
 * Author: sinar
 * 2026/11/26
 */
object ZioRuntime {
  private val runtime: Runtime[Any] = Runtime.default

  /** 供 JamContext / 测试断言：与出口指向同一 Runtime 实例。 */
  private[jam] def underlying: Runtime[Any] = runtime

  def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { implicit u =>
      runtime.unsafe
        .run(effect.mapError {
          case t: Throwable => t
          case other        => new RuntimeException(String.valueOf(other))
        })
        .getOrThrowFiberFailure()
    }

  def runWithClient[A](effect: ZIO[Client, Any, A]): A =
    run(effect.provide(Client.default))

  /** 后台 fork，用于常驻入站 Server。 */
  def forkDaemon[E, A](effect: ZIO[Any, E, A]): Fiber.Runtime[E, A] =
    Unsafe.unsafe { implicit u =>
      runtime.unsafe.fork(effect)
    }
}
