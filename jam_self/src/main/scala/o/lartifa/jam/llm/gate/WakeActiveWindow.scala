package o.lartifa.jam.llm.gate

import zio.{Ref, UIO}

/**
 * 叫醒活跃窗纯逻辑（单测用）：
 * 群忙碌时 Direct 武装 / 续命一段时间，窗内 LLM 跟现网清醒一样。
 * 与 [[NameShutMute]] 分名并存：一个静音、一个叫醒，勿共用 Ref / 配置键。
 */
object WakeActiveWindowLogic {

  val DefaultWakeMs: Long = 1_200_000L // 20 分钟

  final case class WakeWindow(armedAtMs: Long)

  sealed trait CheckResult
  case object Absent extends CheckResult
  case object Expired extends CheckResult
  case object Awake extends CheckResult

  def isEnabled(settings: GateSettings): Boolean = settings.wakeActiveWindowMs > 0L

  def decide(
    settings: GateSettings,
    windowOpt: Option[WakeWindow],
    nowMs: Long,
  ): CheckResult =
    windowOpt match {
      case None => Absent
      case Some(_) if !isEnabled(settings) => Expired
      case Some(w) =>
        val wakeMs = settings.wakeActiveWindowMs
        if (wakeMs <= 0L || (nowMs - w.armedAtMs) >= wakeMs) Expired
        else Awake
    }
}

/**
 * 叫醒活跃窗（按会话键隔离，进程内 Ref；重启可丢，对齐 NameShutMute）。
 */
final class WakeActiveWindow(ref: Ref[Map[String, WakeActiveWindowLogic.WakeWindow]]) {
  import WakeActiveWindowLogic.*

  /** 武装或续命：把 armedAt 刷成 now。 */
  def arm(chatKey: String, nowMs: Long): UIO[Unit] =
    ref.update(_.updated(chatKey, WakeWindow(armedAtMs = nowMs)))

  def clear(chatKey: String): UIO[Unit] =
    ref.update(_ - chatKey)

  def current(chatKey: String): UIO[Option[WakeWindow]] =
    ref.get.map(_.get(chatKey))

  /** 窗内 → Engage；过期清掉后 Engage（由日历再判忙碌）；无窗 → Skip。 */
  def checkAwake(chatKey: String, settings: GateSettings, nowMs: Long): UIO[Boolean] =
    ref.modify { m =>
      decide(settings, m.get(chatKey), nowMs) match {
        case Awake   => (true, m)
        case Absent  => (false, m)
        case Expired => (false, m - chatKey)
      }
    }
}

object WakeActiveWindow {
  def make: UIO[WakeActiveWindow] =
    Ref.make(Map.empty[String, WakeActiveWindowLogic.WakeWindow]).map(new WakeActiveWindow(_))

  lazy val shared: WakeActiveWindow =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make).getOrThrowFiberFailure()
    }
}
