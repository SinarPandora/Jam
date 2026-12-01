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
    reflect: Boolean = false,
    deepThink: Boolean = false,
  ): Task[String] =
    ZIO.attemptBlocking {
      val c = cfg()
      val ep = endpointFor(c, reflect = reflect, deepThink = deepThink)
      if (ep.apiKey.isBlank) {
        val keyHint =
          if (reflect || deepThink) "llm_chat.reflect.api_key / chat.api_key"
          else "llm_chat.chat.api_key"
        throw new IllegalStateException(s"$keyHint 未配置")
      }
      val tokens = maxTokensOverride.map(math.max(16, _)).getOrElse {
        if (webSearch) math.max(ep.maxTokens, 240) else ep.maxTokens
      }
      val timeoutMs =
        if (webSearch) math.max(ep.timeoutMs, 45000)
        else ep.timeoutMs
      val body = compact(
        render(buildPayload(c, system, user, tokens, webSearch, images, imageDetail, reflect, deepThink)),
      )
      val resp = requests.post(
        s"${ep.baseUrl}/chat/completions",
        data = body,
        headers = Map(
          "Content-Type" -> "application/json",
          "Authorization" -> s"Bearer ${ep.apiKey}",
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

  /** 组装请求体（单测可直接断言是否带上搜索工具 / 图片段 / 思考开关） */
  def buildPayload(
    c: LlmChatConfig,
    system: String,
    user: String,
    tokens: Int,
    webSearch: Boolean,
    images: List[String] = Nil,
    imageDetail: String = "low",
    reflect: Boolean = false,
    deepThink: Boolean = false,
  ): JValue = {
    val ep = endpointFor(c, reflect = reflect, deepThink = deepThink)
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
    var base: JObject =
      ("model" -> ep.model) ~
        ("max_tokens" -> tokens) ~
        ("messages" -> List(
          ("role" -> "system") ~ ("content" -> system),
          ("role" -> "user") ~ ("content" -> userContent),
        ))
    if (!ep.thinking) {
      base = base ~ ("temperature" -> ep.temperature)
    }
    base = applyThinkingParams(base, ep)
    if (!webSearch) base
    else
      base ~
        ("tools" -> List(
          ("type" -> "deepseek_web_search"),
          ("type" -> "deepseek_read_url"),
        )) ~
        ("safety_check" -> ("level" -> "high"))
  }

  private def endpointFor(c: LlmChatConfig, reflect: Boolean, deepThink: Boolean): LlmEndpoint =
    if (deepThink) c.reflectEndpoint.copy(thinking = true)
    else if (reflect) c.reflectEndpoint
    else c.chatEndpoint

  private def applyThinkingParams(base: JObject, ep: LlmEndpoint): JObject = {
    val isDeepSeek =
      ep.baseUrl.toLowerCase.contains("deepseek") || ep.model.toLowerCase.contains("deepseek")
    val style = ep.thinkingParamStyle match {
      case LlmChatConfig.ThinkingStyleAuto =>
        if (isDeepSeek) LlmChatConfig.ThinkingStyleDeepSeek else LlmChatConfig.ThinkingStyleOpenAI
      case other => other
    }
    style match {
      case LlmChatConfig.ThinkingStyleDeepSeek =>
        val withToggle = base ~ ("thinking" -> ("type" -> (if (ep.thinking) "enabled" else "disabled")))
        if (ep.thinking && ep.reasoningEffort.nonEmpty)
          withToggle ~ ("reasoning_effort" -> ep.reasoningEffort)
        else withToggle
      case LlmChatConfig.ThinkingStyleOpenAI =>
        if (ep.thinking) {
          val effort = if (ep.reasoningEffort.nonEmpty) ep.reasoningEffort else "low"
          base ~ ("reasoning_effort" -> effort)
        } else base
      case _ =>
        base
    }
  }

  /**
   * 只取 message.content；reasoning_content 等推理字段一律不要。
   * 正文里若夹着思考标记，调用方再用 [[ReplyBubbles.stripThinking]] 剥掉。
   */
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
