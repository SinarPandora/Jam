package o.lartifa.jam.llm.gate

import zio.{Ref, UIO}

/**
 * 叫名闭嘴硬静音纯逻辑（单测用）：
 * Direct 叫名且同条命中收紧闭嘴词后，整段会话 LLM 闲聊静音一段时间；仅 Direct 可整窗解除。
 */
object NameShutMuteLogic {

  /** 起步收紧词表；勿整表复用 TopicStallTracker 拒词。 */
  val DefaultPhrases: List[String] = List(
    "闭嘴",
    "住口",
    "别说了",
    "安静",
    "吵死",
    "烦死",
    "没问你",
  )

  val DefaultAck: String = "好"
  val DefaultMuteMs: Long = 600_000L

  final case class MuteWindow(armedAtMs: Long)

  sealed trait CheckResult
  case object Clear extends CheckResult
  case object Expired extends CheckResult
  final case class Silent(reason: String) extends CheckResult

  def isEnabled(settings: GateSettings): Boolean = settings.nameShutMuteMs > 0L

  def matchesShutPhrase(text: String, settings: GateSettings): Boolean = {
    val t = Option(text).getOrElse("")
    settings.nameShutMutePhrases.iterator.exists { p =>
      val phrase = Option(p).map(_.trim).getOrElse("")
      phrase.nonEmpty && t.contains(phrase)
    }
  }

  def ackText(settings: GateSettings): String = {
    val raw = Option(settings.nameShutMuteAck).map(_.trim).filter(_.nonEmpty)
    raw.getOrElse(DefaultAck)
  }

  def decide(
    settings: GateSettings,
    windowOpt: Option[MuteWindow],
    nowMs: Long,
  ): CheckResult =
    windowOpt match {
      case None => Clear
      case Some(_) if !isEnabled(settings) => Expired
      case Some(w) =>
        val muteMs = settings.nameShutMuteMs
        if (muteMs > 0L && (nowMs - w.armedAtMs) >= muteMs) Expired
        else {
          val remainSec =
            if (muteMs <= 0L) 0L
            else math.max(0L, (muteMs - (nowMs - w.armedAtMs) + 999L) / 1000L)
          Silent(s"叫名闭嘴静音中（约剩 ${remainSec}s）")
        }
    }
}

/**
 * 叫名闭嘴硬静音窗口（按会话键隔离）。
 * 与换题短静默分名并存：只挡 LLM 闲聊；SXDL 不走此状态。
 */
final class NameShutMute(ref: Ref[Map[String, NameShutMuteLogic.MuteWindow]]) {
  import NameShutMuteLogic.*

  def arm(chatKey: String, nowMs: Long): UIO[Unit] =
    ref.update(_.updated(chatKey, MuteWindow(armedAtMs = nowMs)))

  def breakSilence(chatKey: String): UIO[Unit] =
    ref.update(_ - chatKey)

  def current(chatKey: String): UIO[Option[MuteWindow]] =
    ref.get.map(_.get(chatKey))

  def check(chatKey: String, settings: GateSettings, nowMs: Long): UIO[GateDecision] =
    ref.modify { m =>
      decide(settings, m.get(chatKey), nowMs) match {
        case Clear          => (Engage, m)
        case Expired        => (Engage, m - chatKey)
        case Silent(reason) => (Skip(reason), m)
      }
    }
}

object NameShutMute {
  def make: UIO[NameShutMute] =
    Ref.make(Map.empty[String, NameShutMuteLogic.MuteWindow]).map(new NameShutMute(_))

  lazy val shared: NameShutMute =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make).getOrThrowFiberFailure()
    }
}
