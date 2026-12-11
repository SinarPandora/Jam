package o.lartifa.jam.llm

import org.json4s.JsonDSL.*
import org.json4s.jackson.JsonMethods.{compact, parse, render}
import org.json4s.{JArray, JInt, JLong, JObject, JString, JValue}
import zio.{Task, ZIO}

/**
 * OpenAI 兼容 Chat Completions 客户端（requests + json4s）。
 * 网络搜索走 DeepSeek 服务端工具 `deepseek_web_search` / `deepseek_read_url`。
 * 看图走 user content 多段 `image_url`（DeepSeek flash vision）。
 */
class OpenAiChatClient(cfg: () => LLMChatConfig = () => LLMChatConfig.config) {

  private lazy val usesCustomCompleteOverride: Boolean =
    try {
      val m = getClass.getMethod(
        "complete",
        classOf[String],
        classOf[String],
        classOf[Option[Int]],
        classOf[Boolean],
        classOf[List[String]],
        classOf[String],
        classOf[Boolean],
        classOf[Boolean],
      )
      m.getDeclaringClass ne classOf[OpenAiChatClient]
    } catch {
      case _: Throwable => false
    }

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
    completePayload(
      maxTokensOverride = maxTokensOverride,
      webSearch = webSearch,
      reflect = reflect,
      deepThink = deepThink,
      callKind = "",
      hasImages = images.nonEmpty,
    ) { (c, tokens, effortOverride) =>
      buildPayload(
        c,
        system,
        user,
        tokens,
        webSearch,
        images,
        imageDetail,
        reflect,
        deepThink,
        reasoningEffortOverride = effortOverride,
      )
    }

  /**
   * 与 [[complete]] 相同，额外带调用类型标签（写入 usage 日志，便于区分裁判 / 复读 / 闲聊）。
   * 测试替身仍只覆写 `complete` 即可。
   */
  def completeAs(
    callKind: String,
    system: String,
    user: String,
    maxTokensOverride: Option[Int] = None,
    webSearch: Boolean = false,
    images: List[String] = Nil,
    imageDetail: String = "low",
    reflect: Boolean = false,
    deepThink: Boolean = false,
  ): Task[String] =
    if (usesCustomCompleteOverride)
      complete(
        system = system,
        user = user,
        maxTokensOverride = maxTokensOverride,
        webSearch = webSearch,
        images = images,
        imageDetail = imageDetail,
        reflect = reflect,
        deepThink = deepThink,
      )
    else
      completePayload(
        maxTokensOverride = maxTokensOverride,
        webSearch = webSearch,
        reflect = reflect,
        deepThink = deepThink,
        callKind = callKind,
        hasImages = images.nonEmpty,
      ) { (c, tokens, effortOverride) =>
        buildPayload(
          c,
          system,
          user,
          tokens,
          webSearch,
          images,
          imageDetail,
          reflect,
          deepThink,
          reasoningEffortOverride = effortOverride,
        )
      }

  /**
   * 带逐图前置归属说明的多模态请求：每张图前紧跟一条 text 说明（例如 `【附图#1｜发送人：对】`），
   * 避免图片数组只堆在 user 末尾而与发言人错位。
   * 若测试子类覆写了 `complete`，会自动转回 `complete` 保证现有替身不发真实 HTTP。
   */
  def completeAttributed(
    system: String,
    user: String,
    maxTokensOverride: Option[Int] = None,
    webSearch: Boolean = false,
    images: List[OpenAiChatClient.LabeledImage] = Nil,
    imageDetail: String = "low",
    reflect: Boolean = false,
    deepThink: Boolean = false,
  ): Task[String] =
    if (images.isEmpty || usesCustomCompleteOverride)
      complete(
        system = system,
        user = user,
        maxTokensOverride = maxTokensOverride,
        webSearch = webSearch,
        images = images.map(_.dataUrl),
        imageDetail = imageDetail,
        reflect = reflect,
        deepThink = deepThink,
      )
    else
      completePayload(
        maxTokensOverride = maxTokensOverride,
        webSearch = webSearch,
        reflect = reflect,
        deepThink = deepThink,
        callKind = "",
        hasImages = images.nonEmpty,
      ) { (c, tokens, effortOverride) =>
        buildAttributedPayload(
          c,
          system,
          user,
          tokens,
          webSearch,
          images,
          imageDetail,
          reflect,
          deepThink,
          reasoningEffortOverride = effortOverride,
        )
      }

  private def completePayload(
    maxTokensOverride: Option[Int],
    webSearch: Boolean,
    reflect: Boolean,
    deepThink: Boolean,
    callKind: String,
    hasImages: Boolean,
  )(makePayload: (LLMChatConfig, Int, Option[String]) => JValue): Task[String] = {
    val kind =
      resolveCallKind(callKind, reflect = reflect, deepThink = deepThink, webSearch = webSearch, hasImages = hasImages)
    val effortOverride = reasoningEffortOverrideFor(kind, deepThink = deepThink)
    ZIO
      .attemptBlocking {
        val c = cfg()
        val ep = endpointFor(c, reflect = reflect, deepThink = deepThink, reasoningEffortOverride = effortOverride)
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
        val body = compact(render(makePayload(c, tokens, effortOverride)))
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
        resp.text()
      }
      .flatMap { raw =>
        val usage = extractUsage(raw)
        // Info：生产默认可见，便于核对 DeepSeek 前缀缓存命中
        // extractContent 必须包在 attempt 里：裸抛会变成 Die，catchAll 接不住
        ZIO
          .logInfo(s"LLM usage kind=$kind hit=${usage.cacheHit} miss=${usage.cacheMiss} out=${usage.completion}") *>
          ZIO.attempt(extractContent(raw))
      }
  }

  /** 组装请求体（单测可直接断言是否带上搜索工具 / 图片段 / 思考开关） */
  def buildPayload(
    c: LLMChatConfig,
    system: String,
    user: String,
    tokens: Int,
    webSearch: Boolean,
    images: List[String] = Nil,
    imageDetail: String = "low",
    reflect: Boolean = false,
    deepThink: Boolean = false,
    reasoningEffortOverride: Option[String] = None,
  ): JValue =
    buildAttributedPayload(
      c = c,
      system = system,
      user = user,
      tokens = tokens,
      webSearch = webSearch,
      images = images.map(url => OpenAiChatClient.LabeledImage(url, "")),
      imageDetail = imageDetail,
      reflect = reflect,
      deepThink = deepThink,
      reasoningEffortOverride = reasoningEffortOverride,
    )

  /** 组装带逐图前置归属说明的请求体：label 非空时在对应 image_url 前插入一条 text 段。 */
  def buildAttributedPayload(
    c: LLMChatConfig,
    system: String,
    user: String,
    tokens: Int,
    webSearch: Boolean,
    images: List[OpenAiChatClient.LabeledImage] = Nil,
    imageDetail: String = "low",
    reflect: Boolean = false,
    deepThink: Boolean = false,
    reasoningEffortOverride: Option[String] = None,
  ): JValue = {
    val ep =
      endpointFor(
        c,
        reflect = reflect,
        deepThink = deepThink,
        reasoningEffortOverride = reasoningEffortOverride,
      )
    val userContent: JValue =
      if (images.isEmpty) JString(user)
      else {
        val detail = Option(imageDetail).map(_.trim).filter(_.nonEmpty).getOrElse("low")
        val imageParts: List[JObject] = images.flatMap { img =>
          val label = Option(img.label).map(_.trim).getOrElse("")
          val imgPart: JObject =
            ("type" -> "image_url") ~
              ("image_url" -> (("url" -> img.dataUrl) ~ ("detail" -> detail)))
          if (label.isEmpty) List(imgPart)
          else List((("type" -> "text") ~ ("text" -> label)), imgPart)
        }
        val parts: List[JObject] = (("type" -> "text") ~ ("text" -> user)) :: imageParts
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

  /**
   * deepThink / 梦境固定 high；其余例行 reflect 用配置（默认 low）。
   * 不关 thinking，只压思考深度。
   */
  private def reasoningEffortOverrideFor(callKind: String, deepThink: Boolean): Option[String] =
    if (deepThink || callKind == "dream") Some("high")
    else None

  private def endpointFor(
    c: LLMChatConfig,
    reflect: Boolean,
    deepThink: Boolean,
    reasoningEffortOverride: Option[String] = None,
  ): LLMEndpoint = {
    val overrideEffort = reasoningEffortOverride.map(_.trim).filter(_.nonEmpty)
    if (deepThink)
      c.reflectEndpoint.copy(thinking = true, reasoningEffort = overrideEffort.getOrElse("high"))
    else if (reflect)
      overrideEffort match {
        case Some(effort) => c.reflectEndpoint.copy(reasoningEffort = effort)
        case None         => c.reflectEndpoint
      }
    else c.chatEndpoint
  }

  private def applyThinkingParams(base: JObject, ep: LLMEndpoint): JObject = {
    val isDeepSeek =
      ep.baseUrl.toLowerCase.contains("deepseek") || ep.model.toLowerCase.contains("deepseek")
    val style = ep.thinkingParamStyle match {
      case LLMChatConfig.ThinkingStyleAuto =>
        if (isDeepSeek) LLMChatConfig.ThinkingStyleDeepSeek else LLMChatConfig.ThinkingStyleOpenAI
      case other => other
    }
    style match {
      case LLMChatConfig.ThinkingStyleDeepSeek =>
        val withToggle = base ~ ("thinking" -> ("type" -> (if (ep.thinking) "enabled" else "disabled")))
        if (ep.thinking && ep.reasoningEffort.nonEmpty)
          withToggle ~ ("reasoning_effort" -> ep.reasoningEffort)
        else withToggle
      case LLMChatConfig.ThinkingStyleOpenAI =>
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
   * 开思考时若 max_tokens 被推理占满，content 常为空字符串——错误里带上 finish_reason 便于排查。
   */
  def extractContent(rawJson: String): String = {
    val root = parse(rawJson)
    root \ "choices" match {
      case JArray(choices) if choices.nonEmpty =>
        val head = choices.head
        val finish =
          head \ "finish_reason" match {
            case JString(s) => s
            case _          => ""
          }
        val hasReasoning =
          head \ "message" \ "reasoning_content" match {
            case JString(s) if s.trim.nonEmpty => true
            case _                             => false
          }
        head \ "message" \ "content" match {
          case JString(text) if text.trim.nonEmpty => text.trim
          case other =>
            val hint =
              if (hasReasoning)
                s"；有 reasoning_content（finish_reason=$finish，多半是思考占满了 max_tokens）"
              else if (finish.nonEmpty) s"；finish_reason=$finish"
              else ""
            throw new IllegalStateException(s"LLM 响应缺少 message.content: $other$hint")
        }
      case other =>
        throw new IllegalStateException(s"LLM 响应缺少 choices: $other / ${rawJson.take(300)}")
    }
  }

  /** 解析 DeepSeek / OpenAI 兼容的 usage（含前缀缓存命中）。缺字段当 0。 */
  def extractUsage(rawJson: String): OpenAiChatClient.Usage = {
    val usage = parse(rawJson) \ "usage"
    val hit =
      intField(usage, "prompt_cache_hit_tokens")
        .orElse(intField(usage \ "prompt_tokens_details", "cached_tokens"))
        .getOrElse(0)
    val miss = intField(usage, "prompt_cache_miss_tokens").getOrElse {
      val prompt = intField(usage, "prompt_tokens").getOrElse(0)
      math.max(0, prompt - hit)
    }
    val out = intField(usage, "completion_tokens").getOrElse(0)
    OpenAiChatClient.Usage(cacheHit = hit, cacheMiss = miss, completion = out)
  }

  private def intField(node: JValue, name: String): Option[Int] =
    node \ name match {
      case JInt(n)  => Some(n.toInt)
      case JLong(n) => Some(n.toInt)
      case _        => None
    }

  private def resolveCallKind(
    callKind: String,
    reflect: Boolean,
    deepThink: Boolean,
    webSearch: Boolean,
    hasImages: Boolean,
  ): String = {
    val trimmed = Option(callKind).map(_.trim).filter(_.nonEmpty)
    trimmed.getOrElse {
      if (deepThink) "deep_think"
      else if (reflect) "reflect"
      else if (webSearch && hasImages) "chat_vision_web"
      else if (webSearch) "chat_web"
      else if (hasImages) "chat_vision"
      else "chat"
    }
  }

}

object OpenAiChatClient {
  final case class LabeledImage(dataUrl: String, label: String = "")
  final case class Usage(cacheHit: Int, cacheMiss: Int, completion: Int)
  val shared: OpenAiChatClient = new OpenAiChatClient()
}
