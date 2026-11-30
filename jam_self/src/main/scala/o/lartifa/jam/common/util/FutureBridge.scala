package o.lartifa.jam.common.util

import o.lartifa.jam.pool.ThreadPools
import zio.{Task, ZIO}

import scala.concurrent.Future

/**
 * 热路径边缘：把仍返回 Future 的 Slick / Pekko / Executable 树桥成 ZIO（#41）。
 *
 * 退役清单（#43）：MessagePool 已改 Blocks SQL + Task；
 * DBVarPool 窄竖切已改 Blocks SQL（对外仍 Future）；
 * Interactive Register/Search 已改 Promise 回执（不再经 ExtraActor）；
 * 仍桥：StepPool.goto 与 Executable 指令树、
 * 彩云小梦 ExtraActor、Groovy ScriptRunner、插件安装器返回的 Future。
 *
 * Author: sinar
 * 2026/11/28
 */
object FutureBridge {
  private implicit val ec: scala.concurrent.ExecutionContext = ThreadPools.DEFAULT

  def apply[A](fa: => Future[A]): Task[A] =
    ZIO.fromFuture(_ => fa)
}
