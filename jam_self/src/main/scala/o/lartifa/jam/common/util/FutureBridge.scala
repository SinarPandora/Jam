package o.lartifa.jam.common.util

import o.lartifa.jam.pool.ThreadPools
import zio.{Task, ZIO}

import scala.concurrent.Future

/**
 * 热路径边缘：把仍返回 Future 的 Slick / Pekko / Executable 树桥成 ZIO（#41）。
 *
 * 退役清单（#43）：MessagePool / DBVarPool / 推送·图库·插件表 已改 Blocks SQL；
 * StepPool.goto 已改 Task（Executable 叶仍 Future，池内桥）；
 * InteractiveSession 已改 Queue+Fiber；
 * 仍桥：Executable 指令树、彩云小梦 ExtraActor、Groovy ScriptRunner、
 * Story Slick（挂退役小梦 ticket）。
 *
 * Author: sinar
 * 2026/11/28
 */
object FutureBridge {
  private implicit val ec: scala.concurrent.ExecutionContext = ThreadPools.DEFAULT

  def apply[A](fa: => Future[A]): Task[A] =
    ZIO.fromFuture(_ => fa)
}
