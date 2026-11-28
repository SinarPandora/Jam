package o.lartifa.jam.pool

import org.apache.pekko.actor.ActorSystem
import o.lartifa.jam.common.config.botConfigFile
import o.lartifa.jam.common.util.LoggerFactory
import o.lartifa.jam.onebot.JamBot
import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.onebot.protocol.api.{BotApi, OutboundGateway}
import zio.http.Client
import zio.{Fiber, Runtime, ZIO}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

/**
 * 果酱（系统）上下文
 * TODO: 更优雅的状态管理
 *
 * Author: sinar
 * 2020/1/4 23:52
 */
object JamContext {
  val bot: AtomicReference[JamBot] = new AtomicReference[JamBot]()
  val initLock: AtomicBoolean = new AtomicBoolean(false)
  val stepPool: AtomicReference[StepPool] = new AtomicReference[StepPool]()
  val cronTaskPool: AtomicReference[CronTaskPool] = new AtomicReference[CronTaskPool]()
  val variablePool: DBVarPool = DBVarPool()
  val loggerFactory: AtomicReference[LoggerFactory] = new AtomicReference[LoggerFactory]()
  val messagePool: MessagePool = new MessagePool()
  val outbound: AtomicReference[OutboundGateway] = new AtomicReference[OutboundGateway]()
  val actorSystem: ActorSystem = ActorSystem("System", config = botConfigFile)

  private var httpApi: () => BotApi = _
  private val zioRuntimeInstalled: AtomicBoolean = new AtomicBoolean(false)

  def setAPIClient(generator: () => BotApi): Unit = this.httpApi = generator

  def apiClient: BotApi = this.httpApi.apply()

  /**
   * Boot 认领共享 [[ZioRuntime]] 为 jam_self 热路径唯一出口（#40）。
   * 可重复调用；不另建 Runtime。
   */
  def installZioRuntime(): Unit =
    zioRuntimeInstalled.set(true)

  def isZioRuntimeInstalled: Boolean = zioRuntimeInstalled.get()

  /** jam_self 同步跑 ZIO：委托进程内唯一 [[ZioRuntime]]。 */
  def runZIO[A](effect: ZIO[Any, Any, A]): A = ZioRuntime.run(effect)

  def runZIOWithClient[A](effect: ZIO[Client, Any, A]): A = ZioRuntime.runWithClient(effect)

  def forkDaemonZIO[E, A](effect: ZIO[Any, E, A]): Fiber.Runtime[E, A] =
    ZioRuntime.forkDaemon(effect)

  /** 与 [[ZioRuntime.underlying]] 同一实例（测试用）。 */
  private[jam] def zioUnderlying: Runtime[Any] = ZioRuntime.underlying
}
