package o.lartifa.jam.llm

import org.json4s.JsonDSL.*
import org.json4s.jackson.JsonMethods.{compact, parse, render}
import org.json4s.{JArray, JObject, JString, JValue}
import zio.{Task, ZIO}

/**
 * OpenAI 兼容 Chat Completions 客户端（requests + json4s）。
 * 网络搜索走 DeepSeek 服务端工具 `deepseek_web_search` / `deepseek_read_url`。
 * 看图走 user content 多段 `image_url`（DeepSeek flash vision）。
 */
class OpenAiChatClient(cfg: () => LlmChatConfig = () => LlmChatConfig.config) {

  def complete(
    system: String,
    user: String,
    maxTokensOverride: Option[Int] = None,
    webSearch: Boolean = false,
    images: List[String] = Nil,
    imageDetail: String = "low",
  ): Task[String] =
    ZIO.attemptBlocking {
      val c = cfg()
      if (c.apiKey.isBlank) throw new IllegalStateException("llm_chat.api_key 未配置")
      val tokens = maxTokensOverride.map(math.max(16, _)).getOrElse {
        if (webSearch) math.max(c.maxTokens, 240) else c.maxTokens
      }
      val timeoutMs = if (webSearch) math.max(c.timeoutMs, 45000) else c.timeoutMs
      val body = compact(render(buildPayload(c, system, user, tokens, webSearch, images, imageDetail)))
      val resp = requests.post(
        s"${c.baseUrl}/chat/completions",
        data = body,
        headers = Map(
          "Content-Type" -> "application/json",
          "Authorization" -> s"Bearer ${c.apiKey}",
        ),
        readTimeout = timeoutMs,
        connectTimeout = math.min(timeoutMs, 10000),
        check = false,
      )
      if (resp.statusCode < 200 || resp.statusCode >= 300) {
        throw new IllegalStateException(s"LLM HTTP ${resp.statusCode}: ${resp.text().take(300)}")
      }
      extractContent(resp.text())
    }

  /** 组装请求体（单测可直接断言是否带上搜索工具 / 图片段） */
  def buildPayload(
    c: LlmChatConfig,
    system: String,
    user: String,
    tokens: Int,
    webSearch: Boolean,
    images: List[String] = Nil,
    imageDetail: String = "low",
  ): JValue = {
    val userContent: JValue =
      if (images.isEmpty) JString(user)
      else {
        val detail = Option(imageDetail).map(_.trim).filter(_.nonEmpty).getOrElse("low")
        val parts: List[JObject] =
          (("type" -> "text") ~ ("text" -> user)) ::
            images.map { url =>
              ("type" -> "image_url") ~
                ("image_url" -> (("url" -> url) ~ ("detail" -> detail)))
            }
        JArray(parts)
      }
    val base: JObject =
      ("model" -> c.model) ~
        ("temperature" -> c.temperature) ~
        ("max_tokens" -> tokens) ~
        ("messages" -> List(
          ("role" -> "system") ~ ("content" -> system),
          ("role" -> "user") ~ ("content" -> userContent),
        ))
    if (!webSearch) base
    else
      base ~
        ("tools" -> List(
          ("type" -> "deepseek_web_search"),
          ("type" -> "deepseek_read_url"),
        )) ~
        ("safety_check" -> ("level" -> "high"))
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
