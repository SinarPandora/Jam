package o.lartifa.jam.common.util

import o.lartifa.jam.onebot.ZioRuntime
import zio.{Task, ZIO}

import scala.concurrent.Future

/**
 * 热路径边缘：把仍返回 Future 的 Slick / Pekko / Groovy ScriptRunner 等桥成 ZIO（#41）。
 *
 * 退役清单（#43）：MessagePool / DBVarPool / VariablePool / VarKey / Condition /
 * 推送·图库·插件表 已改 Blocks SQL 或 Task；
 * StepPool.goto / Executable·Command 指令树 已改 Task；
 * InteractiveSession 已改 Queue+Fiber；
 * 仍桥：Groovy ScriptRunner、Blocks SQL Future 边缘、遗留 Future API。
 * Future 边缘 EC 统一走 [[ZioRuntime.executionContext]]，已去掉 ThreadPools 分池。
 * 彩云小梦 / ExtraActor / Story 跑团 / Pekko ActorSystem 已退役。
 *
 * Author: sinar
 * 2026/11/28
 */
object FutureBridge {
  private implicit val ec: scala.concurrent.ExecutionContext = ZioRuntime.executionContext

  def apply[A](fa: => Future[A]): Task[A] =
    ZIO.fromFuture(_ => fa)
}