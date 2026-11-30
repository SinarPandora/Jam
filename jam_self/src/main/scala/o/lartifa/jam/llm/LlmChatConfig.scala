package o.lartifa.jam.llm

import com.typesafe.config.Config
import o.lartifa.jam.common.config.{DynamicConfigLoader, Reloadable}
import o.lartifa.jam.common.exception.ParseFailException
import o.lartifa.jam.common.util.BetterConfig.*

/**
 * SXDL 未命中时的 LLM 闲聊兜底配置（JAM-59 / M1）。
 * 默认关闭，避免无密钥时影响现网。
 */
case class LlmChatConfig(
  enabled: Boolean,
  baseUrl: String,
  apiKey: String,
  model: String,
  persona: String,
  contextSize: Int,
  temperature: Double,
  timeoutMs: Int,
  maxTokens: Int,
)

object LlmChatConfig extends Reloadable {
  private var _config: Option[LlmChatConfig] = None

  def config: LlmChatConfig =
    _config.getOrElse(throw ParseFailException("在配置尚未初始化前获取了 LLM 闲聊配置，是 BUG，请上报"))

  override def reload(): Unit = {
    val root = DynamicConfigLoader.config
    val conf: Config =
      if (root.hasPath("llm_chat")) root.getConfig("llm_chat")
      else com.typesafe.config.ConfigFactory.empty()
    _config = Some(
      LlmChatConfig(
        enabled = conf.getBooleanOrElse("enabled", default = false),
        baseUrl = conf.getStringOrElse("base_url", "https://api.openai.com/v1").stripSuffix("/"),
        apiKey = conf.getStringOrElse("api_key", ""),
        model = conf.getStringOrElse("model", "gpt-4o-mini"),
        persona = conf.getStringOrElse(
          "persona",
          "你是群里的机器人，说话要像真人闲聊：短、口语、一次只接一个话题。不要用 markdown，不要列点，不要长篇大论。",
        ),
        contextSize = math.max(1, conf.getIntOrElse("context_size", 12)),
        temperature = conf.getDoubleOrElse("temperature", 0.85),
        timeoutMs = math.max(1000, conf.getIntOrElse("timeout_ms", 20000)),
        maxTokens = math.max(16, conf.getIntOrElse("max_tokens", 120)),
      ),
    )
  }
}
