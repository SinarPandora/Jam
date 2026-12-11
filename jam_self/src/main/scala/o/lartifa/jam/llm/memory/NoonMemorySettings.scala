package o.lartifa.jam.llm.memory

import com.typesafe.config.Config
import o.lartifa.jam.common.config.DynamicConfigLoader
import o.lartifa.jam.common.util.BetterConfig.*

/**
 * 中午轻量记忆整理：`llm_chat.memory.noon`。
 * 与生物钟作息分开；默认每天 12 时、近窗 6 小时。
 */
final case class NoonMemorySettings(
  enabled: Boolean = true,
  /** 整点 0–23 */
  hour: Int = 12,
  /** 网感等近窗小时数 */
  windowHours: Int = 6,
)

object NoonMemorySettings {
  def load(root: Config = DynamicConfigLoader.config): NoonMemorySettings = {
    val path = "llm_chat.memory.noon"
    val n =
      if (root.hasPath(path)) root.getConfig(path)
      else com.typesafe.config.ConfigFactory.empty()
    val d = NoonMemorySettings()
    NoonMemorySettings(
      enabled = n.getBooleanOrElse("enabled", d.enabled),
      hour = math.max(0, math.min(23, n.getIntOrElse("hour", d.hour))),
      windowHours = math.max(1, math.min(24, n.getIntOrElse("window_hours", d.windowHours))),
    )
  }
}
