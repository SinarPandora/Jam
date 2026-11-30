package o.lartifa.jam.common.util

import o.lartifa.jam.onebot.ZioRuntime
import zio.{Task, ZIO}

import scala.concurrent.Future

/**
 * 热路径边缘：把仍返回 Future 的遗留 API 桥成 ZIO（#41）。
 *
 * 只用在 Future 叶子边界（如 JamPluginInstaller / JamLoader.reload /
 * Groovy ScriptRunner / cool_apis），聚合与编排一律用 ZIO.foreach / foreachPar，
 * 禁止 ZIO.fromFuture + Future.sequence 假迁移。
 *
 * 退役清单（#43）：MessagePool / DBVarPool / VariablePool / VarKey / Condition /
 * 图库·插件表 已改 Blocks SQL 或 Task；源订阅 / SourceScanner 已整块退役；
 * StepPool.goto / Executable·Command 指令树 已改 Task；
 * InteractiveSession 已改 Queue+Fiber；
 * 仍桥：Groovy ScriptRunner、cool_apis / 插件安装器 / JamLoader.reload。
 * Future 边缘 EC 统一走 [[ZioRuntime.executionContext]]，已去掉 ThreadPools 分池。
 * 彩云小梦 / ExtraActor / Story 跑团 / Pekko ActorSystem / 源订阅 已退役。
 *
 * Author: sinar
 * 2026/11/28
 */
object FutureBridge {
  private implicit val ec: scala.concurrent.ExecutionContext = ZioRuntime.executionContext

  def apply[A](fa: => Future[A]): Task[A] =
    ZIO.fromFuture(_ => fa)
}