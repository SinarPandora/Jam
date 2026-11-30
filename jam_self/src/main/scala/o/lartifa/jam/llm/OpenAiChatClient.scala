package o.lartifa.jam.llm

import org.json4s.JsonDSL.*
import org.json4s.jackson.JsonMethods.{compact, parse, render}
import org.json4s.{JArray, JString, JValue}
import zio.{Task, ZIO}

/**
 * OpenAI 兼容 Chat Completions 客户端（requests + json4s）。
 */
class OpenAiChatClient(cfg: () => LlmChatConfig = () => LlmChatConfig.config) {

  def complete(system: String, user: String, maxTokensOverride: Option[Int] = None): Task[String] =
    ZIO.attemptBlocking {
      val c = cfg()
      if (c.apiKey.isBlank) throw new IllegalStateException("llm_chat.api_key 未配置")
      val tokens = maxTokensOverride.map(math.max(16, _)).getOrElse(c.maxTokens)
      val payload: JValue =
        ("model" -> c.model) ~
          ("temperature" -> c.temperature) ~
          ("max_tokens" -> tokens) ~
          ("messages" -> List(
            ("role" -> "system") ~ ("content" -> system),
            ("role" -> "user") ~ ("content" -> user),
          ))
      val body = compact(render(payload))
      val resp = requests.post(
        s"${c.baseUrl}/chat/completions",
        data = body,
        headers = Map(
          "Content-Type" -> "application/json",
          "Authorization" -> s"Bearer ${c.apiKey}",
        ),
        readTimeout = c.timeoutMs,
        connectTimeout = math.min(c.timeoutMs, 10000),
        check = false,
      )
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        throw new IllegalStateException(s"LLM HTTP ${resp.statusCode}: ${resp.text().take(300)}")
      }
      extractContent(resp.text())
    }

  /** 测试可直接调用的解析入口 */
  def extractContent(rawJson: String): String =
    parse(rawJson) \ "choices" match {
      case JArray(choices) if choices.nonEmpty =>
        choices.head \ "message" \ "content" match {
          case JString(text) if text.trim.nonEmpty => text.trim
          case other =>
            throw new IllegalStateException(s"LLM 响应缺少 message.content: $other")
        }
      case other =>
        throw new IllegalStateException(s"LLM 响应缺少 choices: $other / ${rawJson.take(300)}")
    }
}

object OpenAiChatClient {
  val shared: OpenAiChatClient = new OpenAiChatClient()
}
