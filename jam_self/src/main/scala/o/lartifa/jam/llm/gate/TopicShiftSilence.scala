package o.lartifa.jam.llm.gate

import zio.{Ref, UIO}

/**
 * 换题短静默纯逻辑（单测用）：
 * 群里出现新话头后先旁听若干条人类消息或等待一定毫秒，先到为准。
 */
object TopicShiftSilenceLogic {

  final case class SilenceWindow(
    topicTitle: String,
    armedAtMs: Long,
    seenHumanMessages: Int = 0,
  )

  sealed trait CheckResult
  case object Clear extends CheckResult
  case object Expired extends CheckResult
  final case class Silent(reason: String) extends CheckResult

  def isEnabled(settings: GateSettings): Boolean =
    settings.topicShiftQuietMessages > 0 || settings.topicShiftQuietMs > 0L

  def decide(
    settings: GateSettings,
    windowOpt: Option[SilenceWindow],
    nowMs: Long,
  ): CheckResult =
    windowOpt match {
      case None => Clear
      case Some(_) if !isEnabled(settings) => Expired
      case Some(w) =>
        val msgThresholdMet =
          settings.topicShiftQuietMessages > 0 && w.seenHumanMessages >= settings.topicShiftQuietMessages
        val timeThresholdMet =
          settings.topicShiftQuietMs > 0L && (nowMs - w.armedAtMs) >= settings.topicShiftQuietMs
        if (msgThresholdMet || timeThresholdMet) Expired
        else {
          val elapsedSec = math.max(0L, (nowMs - w.armedAtMs) / 1000L)
          val msgPart =
            if (settings.topicShiftQuietMessages > 0)
              s"${w.seenHumanMessages}/${settings.topicShiftQuietMessages}条"
            else s"${w.seenHumanMessages}条"
          val timePart =
            if (settings.topicShiftQuietMs > 0L)
              s"${elapsedSec}/${settings.topicShiftQuietMs / 1000L}s"
            else s"${elapsedSec}s"
          val topic = Option(w.topicTitle).map(_.trim).filter(_.nonEmpty).getOrElse("新话题")
          Silent(s"换题静默中（$topic，已旁听 $msgPart，$timePart）")
        }
    }
}

/**
 * 换题硬静默窗口状态（按会话键隔离）。
 * 与冷却/速率门禁分离：静默期间不消耗发言额度，@ / 叫名立刻回或机器人主动开口时立即解除。
 */
final class TopicShiftSilence(ref: Ref[Map[String, TopicShiftSilenceLogic.SilenceWindow]]) {
  import TopicShiftSilenceLogic.*

  def arm(chatKey: String, topicTitle: String, nowMs: Long): UIO[Unit] =
    ref.update(_.updated(chatKey, SilenceWindow(topicTitle, armedAtMs = nowMs, seenHumanMessages = 0)))

  def noteHumanMessage(chatKey: String): UIO[Unit] =
    ref.update { m =>
      m.get(chatKey) match {
        case None    => m
        case Some(w) => m.updated(chatKey, w.copy(seenHumanMessages = w.seenHumanMessages + 1))
      }
    }

  def breakSilence(chatKey: String): UIO[Unit] =
    breakSilenceGet(chatKey).unit

  /** 解除并返回原本存在的静默窗（若本就无窗则返回 None）。 */
  def breakSilenceGet(chatKey: String): UIO[Option[TopicShiftSilenceLogic.SilenceWindow]] =
    ref.modify(m => (m.get(chatKey), m - chatKey))

  def current(chatKey: String): UIO[Option[SilenceWindow]] =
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

object TopicShiftSilence {
  def make: UIO[TopicShiftSilence] =
    Ref.make(Map.empty[String, TopicShiftSilenceLogic.SilenceWindow]).map(new TopicShiftSilence(_))

  lazy val shared: TopicShiftSilence =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make).getOrThrowFiberFailure()
    }
}
