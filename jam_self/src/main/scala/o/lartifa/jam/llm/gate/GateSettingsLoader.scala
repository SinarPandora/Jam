package o.lartifa.jam.llm.gate

import com.typesafe.config.Config
import o.lartifa.jam.common.util.BetterConfig.*

import scala.jdk.CollectionConverters.*

/** 从 HOCON 读 [[GateSettings]]（从 LLMChatConfig 拆出压行数）。 */
object GateSettingsLoader {

  def fromConfig(g: Config, defaults: GateSettings = GateSettings.Default): GateSettings =
    GateSettings(
      cooldownMs = math.max(0L, g.getLongOrElse("cooldown_ms", defaults.cooldownMs)),
      maxRepliesPerMin = math.max(1, g.getIntOrElse("max_replies_per_min", defaults.maxRepliesPerMin)),
      topicShiftQuietMessages =
        math.max(0, g.getIntOrElse("topic_shift_quiet_messages", defaults.topicShiftQuietMessages)),
      topicShiftQuietMs =
        math.max(0L, g.getLongOrElse("topic_shift_quiet_ms", defaults.topicShiftQuietMs)),
      nameShutMuteMs = math.max(0L, g.getLongOrElse("name_shut_mute_ms", defaults.nameShutMuteMs)),
      nameShutMutePhrases = readStringList(g, "name_shut_mute_phrases", defaults.nameShutMutePhrases),
      nameShutMuteAck = {
        val raw = g.getStringOrElse("name_shut_mute_ack", defaults.nameShutMuteAck).trim
        if (raw.nonEmpty) raw else NameShutMuteLogic.DefaultAck
      },
      wakeActiveWindowMs =
        math.max(0L, g.getLongOrElse("wake_active_window_ms", defaults.wakeActiveWindowMs)),
      busyAckText = {
        val raw = g.getStringOrElse("busy_ack", defaults.busyAckText).trim
        if (raw.nonEmpty) raw else BusyAckLogic.DefaultAck
      },
      busyAckPhrases = readStringList(g, "busy_ack_phrases", defaults.busyAckPhrases),
    )

  private def readStringList(g: Config, path: String, defaults: List[String]): List[String] =
    if (!g.hasPath(path)) defaults
    else {
      val parsed =
        g.getStringList(path).asScala.iterator.map(_.trim).filter(_.nonEmpty).toList
      if (parsed.nonEmpty) parsed else defaults
    }
}
