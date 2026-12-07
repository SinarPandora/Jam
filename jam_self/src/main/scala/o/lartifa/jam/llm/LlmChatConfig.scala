package o.lartifa.jam.llm

import com.typesafe.config.Config
import o.lartifa.jam.common.config.{BotConfig, DynamicConfigLoader, Reloadable}
import o.lartifa.jam.common.exception.ParseFailException
import o.lartifa.jam.common.util.BetterConfig.*
import o.lartifa.jam.llm.gate.GateSettings
import o.lartifa.jam.llm.memory.neuron.NeuronMemorySettings
import o.lartifa.jam.llm.memory.net_sense.NetSenseSettings
import o.lartifa.jam.llm.memory.preference.PreferenceSettings
import o.lartifa.jam.llm.memory.social.SocialSettings
import o.lartifa.jam.llm.memory.topic_card.TopicCardSettings

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.util.Try

/** 单路 Chat Completions 端点与思考参数。 */
final case class LlmEndpoint(
  baseUrl: String,
  apiKey: String,
  model: String,
  temperature: Double,
  timeoutMs: Int,
  maxTokens: Int,
  thinking: Boolean,
  reasoningEffort: String,
  thinkingParamStyle: String,
)

/**
 * SXDL 未命中时的 LLM 闲聊兜底配置（JAM-59）。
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
  /** 点名 / 私聊 / @ / 带图 时的回复上限 */
  maxTokensRich: Int = 320,
  /** 无人说话后再判要不要补一句；0=关闭 */
  lullMs: Long = 180_000L,
  /** 群复读可跟一句：≥2 不同人类连续同文时问模型跟不跟；false=关闭 */
  echoFollowEnabled: Boolean = true,
  /** 跟读硬过滤：正文最长字数；超长不问模型 */
  echoFollowMaxChars: Int = 40,
  /** 跟读最少不同人类数 */
  echoFollowMinHumans: Int = 2,
  /** 跟/不跟小判定提示；`!R` 时随 echo_follow_file 重读 */
  echoFollowPrompt: String = GroupEchoFollow.DefaultPrompt,
  /** 接话裁判系统提示；`!R` 时随 reply_judge_file 重读 */
  replyJudgePrompt: String = ReplyJudge.DefaultPrompt,
  /** 同会话防抖毫秒；0 表示不等待但仍异步执行 */
  debounceMs: Int,
  /** @deprecated 闲聊主路径已改用 ReplyGate；保留配置兼容，不再参与决策 */
  replyFrequency: Int,
  /** 消息含 @机器人 时跳过防抖与 ReplyGate */
  immediateOnAt: Boolean,
  /** 私聊跳过防抖与 ReplyGate */
  immediateOnPrivate: Boolean,
  /** 注入表达习惯 */
  useExpression: Boolean,
  /** 注入命中的黑话释义 */
  useJargon: Boolean,
  /** 每次采样几条表达习惯 */
  expressionSampleSize: Int,
  /** 回复后按关键词附带表情 */
  appendEmoji: Boolean,
  /** Focus 会话组：每组为 ChatInfo.serialize 键列表 */
  focusGroups: List[List[String]],
  /** Focus 每个兄弟会话取几条近期消息 */
  focusContextSize: Int,
  /**
   * Focus 真共规划：组内合并近况后一次决策、按会话投递。
   * 开启且当前会话在 focus_groups 内时走共规划，不再单聊兜底。
   */
  focusCoplan: Boolean,
  /**
   * Embedding 专用 OpenAI 兼容根路径（勿末尾 `/embeddings`）。
   * 空则回落到 [[baseUrl]]（与闲聊同端点）。
   */
  embeddingBaseUrl: String = "",
  /**
   * Embedding 专用密钥；Ollama 等可填占位如 `ollama`。
   * 空则回落到 [[apiKey]]。
   */
  embeddingApiKey: String = "",
  /** OpenAI 兼容 embedding 模型名；空则关闭向量召回 */
  embeddingModel: String,
  /** 表达习惯走 pgvector 余弦召回（需 embedding_model + 库内向量） */
  useVectorExpression: Boolean,
  /** 表情走 pgvector 余弦召回 */
  useVectorEmoji: Boolean,
  /**
   * 余弦相似度下限（0～1）。pgvector `<=>` 为距离，内部用 `1 - score` 作上限。
   */
  vectorMinScore: Double,
  /** 从短定义句自动写入黑话（如「xx就是yy」） */
  autoLearnJargon: Boolean,
  /** 看图：送给模型的单图体积上限（字节）；0=不限。超限用 MozJPEG 压到上限内 */
  visionMaxBytes: Int,
  /** 看图：长边像素上限；0=不限。超限先缩边再压，省 token */
  visionMaxSide: Int,
  /** 看图：本条最多带几张 */
  visionMaxCount: Int,
  /** 看图：DeepSeek image_url.detail（low 更省） */
  visionDetail: String,
  /** 看图：下载硬顶（字节）；0=不限。CQ 已写明更大或下载后更大则丢弃，默认 20MiB */
  visionDownloadMaxBytes: Int = 20 * 1024 * 1024,
  /** MozJPEG `cjpeg` 路径；空则自动在 Homebrew keg / PATH 查找 */
  visionMozJpegPath: String = "",
  /** 闲聊后自动攒批更新人物笔记 */
  autoPersonMemory: Boolean,
  /** 同发送者攒满几条再合并写回 */
  personMemoryBatchSize: Int,
  /** 同发送者最长攒多久（毫秒）再写回；0=只按条数 */
  personMemoryBatchMs: Int,
  /** 闲聊后自动攒批写会话事件摘要 */
  autoEventMemory: Boolean,
  /** 同会话攒满几条再摘要 */
  eventMemoryBatchSize: Int,
  /** 同会话最长攒多久（毫秒）再摘要；0=只按条数 */
  eventMemoryBatchMs: Int,
  /** 开口前注入最近几条事件摘要 */
  eventMemoryInjectLimit: Int,
  /** 每个会话最多保留几条事件摘要，多的硬删；0=不裁剪 */
  eventRetainMax: Int = 40,
  /** 称呼/关系闲置多久未续命则退役（毫秒） */
  personGraceAddressMs: Long = 90L * 24 * 3600 * 1000,
  /** 偏好/忌口闲置多久未续命则退役（毫秒） */
  personGracePreferenceMs: Long = 21L * 24 * 3600 * 1000,
  /** 主观评价闲置多久未续命则退役（毫秒） */
  personGraceImpressionMs: Long = 7L * 24 * 3600 * 1000,
  /** 抑制墓碑保留多久（毫秒） */
  personSuppressTtlMs: Long = 60L * 24 * 3600 * 1000,
  /** 就寝后跑 dreaming 整理并推梦境给主人 */
  autoDream: Boolean,
  /** 每个开闲聊会话夜间取几条近期消息来整理 */
  dreamContextSize: Int,
  /**
   * 会话工作记忆引擎：`mai_bot` | `neuron` | `topic_card`（互斥，配置 + !R）。
   * 人物笔记 / 做梦不随引擎切换。
   */
  memoryEngine: String,
  /** neuron 引擎参数（mai_bot / topic_card 忽略） */
  neuron: NeuronMemorySettings = NeuronMemorySettings(),
  /** topic_card 引擎参数（mai_bot / neuron 忽略） */
  topicCard: TopicCardSettings = TopicCardSettings(),
  /** mai_bot 开口门禁 */
  maiBotGate: GateSettings = GateSettings.MaiBotDefault,
  /** neuron 开口门禁 */
  neuronGate: GateSettings = GateSettings.NeuronDefault,
  /** topic_card 开口门禁 */
  topicCardGate: GateSettings = GateSettings.TopicCardDefault,
  /** 同一人连发首句等待；0=来一句判一句 */
  burstMs: Long = 2000L,
  /** 同一人连发第 2 句起的延长等待 */
  burstContinueMs: Long = 4500L,
  /** 单批连发总等待封顶 */
  burstMaxWaitMs: Long = 15_000L,
  /** 极短 @ / 喊名字起手句轻等；0=立即回 */
  shortImmediateWaitMs: Long = 600L,
  /** 刚回过别人后，旁白提示持续多久；0=关 */
  attentionMs: Long = 90_000L,
  /** 普通群聊按字数延迟时，每秒大约几个字 */
  typingCharsPerSec: Double = 15.0,
  /** 按字数延迟的上限（毫秒） */
  typingMaxMs: Int = 3000,
  /** 正在生成或打字等待时遇到新消息的处理策略：immediate_only | newer_approved */
  replyInterruptMode: String = LlmChatConfig.ReplyInterruptImmediateOnly,
  /** 闲聊回复规则提示；`!R` 时随 reply_rules_file 重读 */
  replyRulesPrompt: String = ChatPromptBuilder.DefaultRules,
  /** 人物印象笔记合并提示；`!R` 时随 person_memory_file 重读 */
  personMemoryPrompt: String = PersonMemoryMerge.DefaultPrompt,
  /** 会话事件摘要提示；`!R` 时随 event_memory_file 重读 */
  eventMemoryPrompt: String = EventMemorySummarize.DefaultPrompt,
  /** 夜间做梦提示；`!R` 时随 dream_file 重读 */
  dreamPrompt: String = DreamNarrative.DefaultPrompt,
  /** 聊天主力是否开启思考；默认 false 保证快速与短回复预算不被思考吃掉 */
  thinking: Boolean = false,
  /** 反思（人物笔记、事件摘要、做梦）专用端点；空则回落到 baseUrl */
  reflectBaseUrl: String = "",
  /** 反思专用密钥；空则回落到 apiKey */
  reflectApiKey: String = "",
  /** 反思专用模型；空则回落到 model */
  reflectModel: String = "",
  /** 反思（记忆整理、做梦）是否开启思考；默认 true */
  reflectThinking: Boolean = true,
  /** 反思思考深度：low | medium | high | max */
  reflectReasoningEffort: String = "low",
  /** 反思单次最大 token（思考过程计入其中） */
  reflectMaxTokens: Int = 2048,
  /** 反思请求超时毫秒 */
  reflectTimeoutMs: Int = 60000,
  /** 思考参数风格：auto | deepseek | openai | none */
  thinkingParamStyle: String = LlmChatConfig.ThinkingStyleAuto,
  /** 「2. 详细设定.txt」原文；按行切块后向量召回，不整段注入 */
  personaFactsText: String = "",
  /** 详细设定召回条数上限 */
  personaFactsTopK: Int = 2,
  /** 详细设定余弦相似度下限（0～1） */
  personaFactsMinScore: Double = 0.55,
  /**
   * 详细设定有效正文不超过该字数时整段常驻静默背景；
   * 超长才走向量召回。0=始终走向量。
   */
  personaFactsInlineMaxChars: Int = 1200,
  /** 普通群聊代码侧字符上限（0=不限） */
  maxChars: Int = 60,
  /** 点名 / 私聊 / @ / 看图 代码侧字符上限（0=不限） */
  maxCharsRich: Int = 160,
  /** 同会话认真思考冷却毫秒（0=关闭）；冷却期内普通群聊「想」降级为短回，@ / 私聊不限制 */
  thinkCooldownMs: Long = 120_000L,
  /** 正在深度思考时，同会话后续消息先挂起不发，等思考发完或失败后再重跑一轮「何时回复」；false 则按原策略立即打断或跳过 */
  waitForThink: Boolean = true,
  /** 普通闲聊按分割标点（括号引号等内除外）分段并有概率两两合并发送；false 则整条发 */
  splitReplyInTwo: Boolean = true,
  /** 碎成多条无意义短气泡时是否换成「一时说不清」；false = 原样发出去 */
  softJunkGuard: Boolean = true,
  /** 启用多候选话题整理与「1 深追 + 2 点一下」开口预算；false 退回旧单线单字裁判 */
  interjectionBudgetEnabled: Boolean = true,
  /** 普通群聊停顿多久后触发一次多线裁判（毫秒） */
  interjectionDebounceMs: Long = 1200L,
  /** 群热闹不停说话时，从首条未判消息起算的最长等待上限（毫秒） */
  interjectionMaxWaitMs: Long = 4500L,
  /** 未判有效人类消息攒满几条时直接触发一轮裁判 */
  interjectionMaxPendingMsgs: Int = 5,
  /** 每次最多整理几条候选线送给裁判 */
  judgeMaxLines: Int = 4,
  /** 单次开口硬顶：最多深追几条线 */
  maxDeepLines: Int = 1,
  /** 单次开口硬顶：最多点一下几条线 */
  maxLightLines: Int = 2,
  /** 单条「点一下」代码侧字符上限 */
  lightReplyMaxChars: Int = 32,
  /** 群友引用机器人消息（且未 @ 他人）时直接抢答 */
  immediateOnQuoteBot: Boolean = true,
  /** 所回话题不是群里最新一条时，自动前置引用回复指明对象 */
  quoteReplyWhenInterleaved: Boolean = true,
) {

  /** 实际请求 embedding 用的根路径（已去尾斜杠） */
  def resolvedEmbeddingBaseUrl: String = {
    val raw = Option(embeddingBaseUrl).map(_.trim).filter(_.nonEmpty).getOrElse(baseUrl)
    raw.stripSuffix("/")
  }

  /** 实际请求 embedding 用的密钥（可含 Ollama 占位） */
  def resolvedEmbeddingApiKey: String =
    Option(embeddingApiKey).map(_.trim).filter(_.nonEmpty).getOrElse(apiKey)

  /** 实际请求反思（记忆/做梦）用的根路径（已去尾斜杠） */
  def resolvedReflectBaseUrl: String = {
    val raw = Option(reflectBaseUrl).map(_.trim).filter(_.nonEmpty).getOrElse(baseUrl)
    raw.stripSuffix("/")
  }

  /** 实际请求反思用的密钥 */
  def resolvedReflectApiKey: String =
    Option(reflectApiKey).map(_.trim).filter(_.nonEmpty).getOrElse(apiKey)

  /** 实际请求反思用的模型名 */
  def resolvedReflectModel: String =
    Option(reflectModel).map(_.trim).filter(_.nonEmpty).getOrElse(model)

  def chatEndpoint: LlmEndpoint =
    LlmEndpoint(
      baseUrl = baseUrl,
      apiKey = apiKey,
      model = model,
      temperature = temperature,
      timeoutMs = timeoutMs,
      maxTokens = maxTokens,
      thinking = thinking,
      reasoningEffort = "",
      thinkingParamStyle = thinkingParamStyle,
    )

  def reflectEndpoint: LlmEndpoint =
    LlmEndpoint(
      baseUrl = resolvedReflectBaseUrl,
      apiKey = resolvedReflectApiKey,
      model = resolvedReflectModel,
      temperature = temperature,
      timeoutMs = reflectTimeoutMs,
      maxTokens = reflectMaxTokens,
      thinking = reflectThinking,
      reasoningEffort = reflectReasoningEffort,
      thinkingParamStyle = thinkingParamStyle,
    )
}

object LlmChatConfig extends Reloadable {
  val ReplyInterruptImmediateOnly: String = "immediate_only"
  val ReplyInterruptNewerApproved: String = "newer_approved"

  private[llm] def normalizeReplyInterruptMode(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case "newer_approved" | "newer" => ReplyInterruptNewerApproved
      case _                          => ReplyInterruptImmediateOnly
    }

  val ThinkingStyleAuto: String = "auto"
  val ThinkingStyleDeepSeek: String = "deepseek"
  val ThinkingStyleOpenAI: String = "openai"
  val ThinkingStyleNone: String = "none"

  private[llm] def normalizeThinkingStyle(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case "deepseek"     => ThinkingStyleDeepSeek
      case "openai"       => ThinkingStyleOpenAI
      case "none" | "off" => ThinkingStyleNone
      case _              => ThinkingStyleAuto
    }

  private[llm] def normalizeReasoningEffort(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case v @ ("low" | "medium" | "high" | "max" | "minimal" | "xhigh") => v
      case ""                                                             => ""
      case _                                                              => "low"
    }

  private var _config: Option[LlmChatConfig] = None

  def config: LlmChatConfig =
    _config.getOrElse(throw ParseFailException("在配置尚未初始化前获取了 LLM 闲聊配置，是 BUG，请上报"))

  private def sub(conf: Config, path: String): Config =
    if (conf.hasPath(path)) conf.getConfig(path)
    else com.typesafe.config.ConfigFactory.empty()

  override def reload(): Unit = {
    _config = Some(fromRoot(DynamicConfigLoader.config))
    PersonaFactsSync.scheduleAfterReload()
  }

  private[llm] def fromRoot(
    root: Config,
    jamConfigPath: String = BotConfig.jamConfigFile,
  ): LlmChatConfig = {
    val conf: Config = sub(root, "llm_chat")
    val chat = sub(conf, "chat")
    val reply = sub(conf, "reply")
    val style = sub(conf, "style")
    val vision = sub(conf, "vision")
    val memory = sub(conf, "memory")
    val person = sub(memory, "person")
    val event = sub(memory, "event")
    val dream = sub(memory, "dream")
    val reflect = sub(conf, "reflect")
    val embedding = sub(conf, "embedding")
    val focus = sub(conf, "focus")

    LlmChatConfig(
      enabled = conf.getBooleanOrElse("enabled", default = false),
      // 默认 DeepSeek OpenAI 兼容根路径；换他家时改 chat.base_url / chat.model 即可
      baseUrl = chat.getStringOrElse("base_url", "https://api.deepseek.com/v1").stripSuffix("/"),
      // 生产可用环境变量 JAM_LLM_API_KEY / OPENAI_API_KEY，避免密钥进 SXDL 仓库
      apiKey = sys.env
        .get("JAM_LLM_API_KEY")
        .orElse(sys.env.get("OPENAI_API_KEY"))
        .filter(_.nonEmpty)
        .getOrElse(chat.getStringOrElse("api_key", "")),
      model = chat.getStringOrElse("model", "deepseek-flash"),
      persona = resolvePersona(chat, jamConfigPath),
      personaFactsText = resolveOptionalTextFile(
        chat,
        fileKey = "persona_facts_file",
        inlineKey = "persona_facts",
        defaultText = "",
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.chat",
      ),
      personaFactsTopK = math.max(0, chat.getIntOrElse("persona_facts_top_k", 2)),
      personaFactsMinScore = math.max(
        0.0,
        math.min(1.0, chat.getDoubleOrElse("persona_facts_min_score", 0.55)),
      ),
      personaFactsInlineMaxChars =
        math.max(0, chat.getIntOrElse("persona_facts_inline_max_chars", 1200)),
      contextSize = readMaiBotContextSize(
        conf,
        fallback = math.max(1, chat.getIntOrElse("context_size", 12)),
      ),
      temperature = chat.getDoubleOrElse("temperature", 0.85),
      timeoutMs = math.max(1000, chat.getIntOrElse("timeout_ms", 20000)),
      maxTokens = math.max(16, chat.getIntOrElse("max_tokens", 120)),
      maxTokensRich = math.max(16, chat.getIntOrElse("max_tokens_rich", 320)),
      maxChars = math.max(0, chat.getIntOrElse("max_chars", 60)),
      maxCharsRich = math.max(0, chat.getIntOrElse("max_chars_rich", 160)),
      thinking = chat.getBooleanOrElse("thinking", default = false),
      thinkingParamStyle = normalizeThinkingStyle(
        chat.getStringOrElse("thinking_param_style", ThinkingStyleAuto),
      ),
      replyJudgePrompt = resolveTextFile(
        reply,
        fileKey = "judge_file",
        inlineKey = "judge",
        defaultText = ReplyJudge.DefaultPrompt,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.reply",
      ),
      replyRulesPrompt = resolveTextFile(
        reply,
        fileKey = "rules_file",
        inlineKey = "rules",
        defaultText = ChatPromptBuilder.DefaultRules,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.reply",
      ),
      lullMs = math.max(0L, reply.getLongOrElse("lull_ms", 180_000L)),
      echoFollowEnabled = reply.getBooleanOrElse("echo_follow_enabled", default = true),
      echoFollowMaxChars = math.max(1, reply.getIntOrElse("echo_follow_max_chars", 40)),
      echoFollowMinHumans = math.max(2, reply.getIntOrElse("echo_follow_min_humans", 2)),
      echoFollowPrompt = resolveTextFile(
        reply,
        fileKey = "echo_follow_file",
        inlineKey = "echo_follow",
        defaultText = GroupEchoFollow.DefaultPrompt,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.reply",
      ),
      thinkCooldownMs = math.max(0L, reply.getLongOrElse("think_cooldown_ms", 120_000L)),
      waitForThink = reply.getBooleanOrElse("wait_for_think", default = true),
      splitReplyInTwo = reply.getBooleanOrElse("split_in_two", default = true),
      softJunkGuard = reply.getBooleanOrElse("soft_junk_guard", default = true),
      burstMs = math.max(0L, reply.getLongOrElse("burst_ms", 2000L)),
      burstContinueMs = math.max(0L, reply.getLongOrElse("burst_continue_ms", 4500L)),
      burstMaxWaitMs = math.max(0L, reply.getLongOrElse("burst_max_wait_ms", 15_000L)),
      shortImmediateWaitMs = math.max(0L, reply.getLongOrElse("short_immediate_wait_ms", 600L)),
      attentionMs = math.max(0L, reply.getLongOrElse("attention_ms", 90_000L)),
      typingCharsPerSec = math.max(1.0, reply.getDoubleOrElse("typing_chars_per_sec", 15.0)),
      typingMaxMs = math.max(0, reply.getIntOrElse("typing_max_ms", 3000)),
      replyInterruptMode = normalizeReplyInterruptMode(
        reply.getStringOrElse("interrupt_mode", ReplyInterruptImmediateOnly),
      ),
      immediateOnAt = reply.getBooleanOrElse("immediate_on_at", default = true),
      immediateOnPrivate = reply.getBooleanOrElse("immediate_on_private", default = true),
      debounceMs = math.max(0, reply.getIntOrElse("debounce_ms", 1200)),
      interjectionBudgetEnabled =
        reply.getBooleanOrElse("interjection_budget_enabled", default = true),
      interjectionDebounceMs =
        math.max(0L, reply.getLongOrElse("interjection_debounce_ms", 1200L)),
      interjectionMaxWaitMs =
        math.max(0L, reply.getLongOrElse("interjection_max_wait_ms", 4500L)),
      interjectionMaxPendingMsgs =
        math.max(1, reply.getIntOrElse("interjection_max_pending_msgs", 5)),
      judgeMaxLines = math.max(1, reply.getIntOrElse("judge_max_lines", 4)),
      maxDeepLines = math.max(0, reply.getIntOrElse("max_deep_lines", 1)),
      maxLightLines = math.max(0, reply.getIntOrElse("max_light_lines", 2)),
      lightReplyMaxChars = math.max(8, reply.getIntOrElse("light_reply_max_chars", 32)),
      immediateOnQuoteBot = reply.getBooleanOrElse("immediate_on_quote_bot", default = true),
      quoteReplyWhenInterleaved =
        reply.getBooleanOrElse("quote_reply_when_interleaved", default = true),
      replyFrequency = 100,
      useExpression = style.getBooleanOrElse("use_expression", default = true),
      expressionSampleSize = math.max(0, style.getIntOrElse("expression_sample_size", 3)),
      useJargon = style.getBooleanOrElse("use_jargon", default = true),
      autoLearnJargon = style.getBooleanOrElse("auto_learn_jargon", default = true),
      appendEmoji = style.getBooleanOrElse("append_emoji", default = false),
      useVectorExpression = style.getBooleanOrElse("use_vector_expression", default = false),
      useVectorEmoji = style.getBooleanOrElse("use_vector_emoji", default = false),
      vectorMinScore = math.max(0.0, math.min(1.0, style.getDoubleOrElse("vector_min_score", 0.35))),
      visionMaxBytes = math.max(0, vision.getIntOrElse("max_bytes", 4 * 1024 * 1024)),
      visionMaxSide = math.max(0, vision.getIntOrElse("max_side", 2048)),
      visionMaxCount = math.max(0, vision.getIntOrElse("max_count", 3)),
      visionDetail = {
        val d = vision.getStringOrElse("detail", "low").trim.toLowerCase
        if (Set("low", "high", "original", "auto").contains(d)) d else "low"
      },
      visionDownloadMaxBytes =
        math.max(0, vision.getIntOrElse("download_max_bytes", 20 * 1024 * 1024)),
      visionMozJpegPath = vision.getStringOrElse("mozjpeg_path", "").trim,
      memoryEngine = readMemoryEngine(conf),
      neuron = readNeuronSettings(conf),
      topicCard = readTopicCardSettings(conf),
      maiBotGate = readGateSettings(sub(memory, "mai_bot.gate"), GateSettings.MaiBotDefault),
      neuronGate = readGateSettings(sub(memory, "neuron.gate"), GateSettings.NeuronDefault),
      topicCardGate = readGateSettings(sub(memory, "topic_card.gate"), GateSettings.TopicCardDefault),
      autoPersonMemory = person.getBooleanOrElse("enabled", default = true),
      personMemoryBatchSize = math.max(1, person.getIntOrElse("batch_size", 6)),
      personMemoryBatchMs = math.max(0, person.getIntOrElse("batch_ms", 180_000)),
      personMemoryPrompt = resolveTextFile(
        person,
        fileKey = "file",
        inlineKey = "prompt",
        defaultText = PersonMemoryMerge.DefaultPrompt,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.memory.person",
      ),
      autoEventMemory = event.getBooleanOrElse("enabled", default = true),
      eventMemoryBatchSize = math.max(1, event.getIntOrElse("batch_size", 8)),
      eventMemoryBatchMs = math.max(0, event.getIntOrElse("batch_ms", 300_000)),
      eventMemoryInjectLimit = math.max(0, event.getIntOrElse("inject_limit", 4)),
      eventRetainMax = math.max(0, event.getIntOrElse("retain_max", 40)),
      personGraceAddressMs = math.max(0L, person.getLongOrElse("grace_address_ms", 90L * 24 * 3600 * 1000)),
      personGracePreferenceMs = math.max(0L, person.getLongOrElse("grace_preference_ms", 21L * 24 * 3600 * 1000)),
      personGraceImpressionMs = math.max(0L, person.getLongOrElse("grace_impression_ms", 7L * 24 * 3600 * 1000)),
      personSuppressTtlMs = math.max(0L, person.getLongOrElse("suppress_ttl_ms", 60L * 24 * 3600 * 1000)),
      eventMemoryPrompt = resolveTextFile(
        event,
        fileKey = "file",
        inlineKey = "prompt",
        defaultText = EventMemorySummarize.DefaultPrompt,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.memory.event",
      ),
      autoDream = dream.getBooleanOrElse("enabled", default = true),
      dreamContextSize = math.max(2, dream.getIntOrElse("context_size", 12)),
      dreamPrompt = resolveTextFile(
        dream,
        fileKey = "file",
        inlineKey = "prompt",
        defaultText = DreamNarrative.DefaultPrompt,
        jamConfigPath = jamConfigPath,
        scopePrefix = "llm_chat.memory.dream",
      ),
      reflectBaseUrl = reflect.getStringOrElse("base_url", "").stripSuffix("/"),
      reflectApiKey = sys.env
        .get("JAM_LLM_REFLECT_API_KEY")
        .filter(_.nonEmpty)
        .getOrElse(reflect.getStringOrElse("api_key", "")),
      reflectModel = reflect.getStringOrElse("model", ""),
      reflectThinking = reflect.getBooleanOrElse("thinking", default = true),
      reflectReasoningEffort = normalizeReasoningEffort(
        reflect.getStringOrElse("reasoning_effort", "low"),
      ),
      reflectMaxTokens = math.max(64, reflect.getIntOrElse("max_tokens", 2048)),
      reflectTimeoutMs = math.max(1000, reflect.getIntOrElse("timeout_ms", 60000)),
      embeddingBaseUrl = embedding.getStringOrElse("base_url", "").stripSuffix("/"),
      embeddingApiKey = sys.env
        .get("JAM_LLM_EMBEDDING_API_KEY")
        .filter(_.nonEmpty)
        .getOrElse(embedding.getStringOrElse("api_key", "")),
      embeddingModel = embedding.getStringOrElse("model", ""),
      focusGroups = readFocusGroups(focus),
      focusContextSize = math.max(0, focus.getIntOrElse("context_size", 6)),
      focusCoplan = focus.getBooleanOrElse("coplan", default = false),
    )
  }

  private def readGateSettings(g: Config, defaults: GateSettings): GateSettings =
    GateSettings(
      cooldownMs = math.max(0L, g.getLongOrElse("cooldown_ms", defaults.cooldownMs)),
      maxRepliesPerMin = math.max(1, g.getIntOrElse("max_replies_per_min", defaults.maxRepliesPerMin)),
      silenceHumanMsgs = defaults.silenceHumanMsgs,
      useWeakRelevance = defaults.useWeakRelevance,
      useNeuronRelevance = defaults.useNeuronRelevance,
    )

  private[llm] def readMemoryEngine(conf: Config): String = {
    val raw =
      if (conf.hasPath("memory.engine")) conf.getString("memory.engine")
      else "mai_bot"
    val n = raw.trim.toLowerCase
    n match {
      case "neuron" => "neuron"
      case "topic_card" | "topiccard" | "topic-card" => "topic_card"
      case "mai_bot" | "maibot" | "default" | "" => "mai_bot"
      case other => other
    }
  }

  private def readMaiBotContextSize(conf: Config, fallback: Int): Int = {
    val fromNested =
      if (conf.hasPath("memory.mai_bot.context_size")) Some(conf.getInt("memory.mai_bot.context_size"))
      else None
    math.max(1, fromNested.getOrElse(fallback))
  }

  private def readNeuronSettings(conf: Config): NeuronMemorySettings = {
    val n = sub(conf, "memory.neuron")
    NeuronMemorySettings(
      contextSize = math.max(1, n.getIntOrElse("context_size", 8)),
      newTopicMinScore =
        math.max(0.0, math.min(1.0, n.getDoubleOrElse("new_topic_min_score", 0.35))),
      activeTimeLimit = math.max(1, n.getIntOrElse("active_time_limit", 60)),
      activationKeep = math.max(1, n.getIntOrElse("activation_keep", 10)),
      tempGcLimit = math.max(1, n.getIntOrElse("temp_gc_limit", 120)),
      wallIdleMs = math.max(0L, n.getLongOrElse("wall_idle_ms", 1_800_000L)),
      recallTopK = math.max(0, n.getIntOrElse("recall_top_k", 20)),
      maxActive = math.max(1, n.getIntOrElse("max_active", 8)),
      maxSnippets = math.max(1, n.getIntOrElse("max_snippets", 12)),
    )
  }

  private def readTopicCardSettings(conf: Config): TopicCardSettings = {
    val d = TopicCardSettings()
    val n = sub(conf, "memory.topic_card")
    TopicCardSettings(
      contextSize = math.max(1, n.getIntOrElse("context_size", d.contextSize)),
      batchSize = math.max(1, n.getIntOrElse("batch_size", d.batchSize)),
      batchIdleMs = math.max(0L, n.getLongOrElse("batch_idle_ms", d.batchIdleMs)),
      mergeWindowMs = math.max(0L, n.getLongOrElse("merge_window_ms", d.mergeWindowMs)),
      maxMergeCandidates = math.max(1, n.getIntOrElse("max_merge_candidates", d.maxMergeCandidates)),
      recallTopK = math.max(0, n.getIntOrElse("recall_top_k", d.recallTopK)),
      minSemanticScore =
        math.max(0.0, math.min(1.0, n.getDoubleOrElse("min_semantic_score", d.minSemanticScore))),
      semanticWeight =
        math.max(0.0, math.min(1.0, n.getDoubleOrElse("semantic_weight", d.semanticWeight))),
      recencyWeight =
        math.max(0.0, math.min(1.0, n.getDoubleOrElse("recency_weight", d.recencyWeight))),
      recencyHalfLifeHours =
        math.max(0.5, n.getDoubleOrElse("recency_half_life_hours", d.recencyHalfLifeHours)),
      maxPromptChars = math.max(0, n.getIntOrElse("max_prompt_chars", d.maxPromptChars)),
      recapMaxPromptChars =
        math.max(0, n.getIntOrElse("recap_max_prompt_chars", d.recapMaxPromptChars)),
      recapMaxCards = math.max(0, n.getIntOrElse("recap_max_cards", d.recapMaxCards)),
      recapMaxTokens = math.max(16, n.getIntOrElse("recap_max_tokens", d.recapMaxTokens)),
      recapMaxChars = math.max(16, n.getIntOrElse("recap_max_chars", d.recapMaxChars)),
      drainTimeoutMs = math.max(0L, n.getLongOrElse("drain_timeout_ms", d.drainTimeoutMs)),
      social = readSocialSettings(n),
      preference = readPreferenceSettings(n),
      netSense = readNetSenseSettings(n),
    )
  }

  private def readNetSenseSettings(topicCardConf: Config): NetSenseSettings = {
    val d = NetSenseSettings()
    val n = sub(topicCardConf, "net_sense")
    NetSenseSettings(
      enabled = n.getBooleanOrElse("enabled", d.enabled),
      maxPromptTerms = math.max(0, n.getIntOrElse("max_prompt_terms", d.maxPromptTerms)),
      maxPromptChars = math.max(40, n.getIntOrElse("max_prompt_chars", d.maxPromptChars)),
      taughtConfidence =
        math.max(1, math.min(5, n.getIntOrElse("taught_confidence", d.taughtConfidence))),
      nightlyConfidence =
        math.max(1, math.min(5, n.getIntOrElse("nightly_confidence", d.nightlyConfidence))),
      legacyConfidence =
        math.max(1, math.min(5, n.getIntOrElse("legacy_confidence", d.legacyConfidence))),
      manualConfidence =
        math.max(1, math.min(5, n.getIntOrElse("manual_confidence", d.manualConfidence))),
      nightlyCardLimit = math.max(1, n.getIntOrElse("nightly_card_limit", d.nightlyCardLimit)),
      nightlyMessageLimit =
        math.max(10, n.getIntOrElse("nightly_message_limit", d.nightlyMessageLimit)),
      nightlyMinRepeat = math.max(2, n.getIntOrElse("nightly_min_repeat", d.nightlyMinRepeat)),
      suppressTtlDays = math.max(1, n.getIntOrElse("suppress_ttl_days", d.suppressTtlDays)),
      fastReflectEnabled = n.getBooleanOrElse("fast_reflect_enabled", d.fastReflectEnabled),
      fastNeighborLimit = math.max(0, n.getIntOrElse("fast_neighbor_limit", d.fastNeighborLimit)),
      fastNeighborWindowMs =
        math.max(0L, n.getLongOrElse("fast_neighbor_window_ms", d.fastNeighborWindowMs)),
      fastReflectSignals = n.getStringListOrElse("fast_reflect_signals", d.fastReflectSignals),
      staleIdleDays = math.max(1, n.getIntOrElse("stale_idle_days", d.staleIdleDays)),
      staleMaxConfidence =
        math.max(1, math.min(5, n.getIntOrElse("stale_max_confidence", d.staleMaxConfidence))),
    )
  }

  private def readPreferenceSettings(topicCardConf: Config): PreferenceSettings = {
    val d = PreferenceSettings()
    val n = sub(topicCardConf, "preference")
    PreferenceSettings(
      enabled = n.getBooleanOrElse("enabled", d.enabled),
      maxLearned = math.max(1, n.getIntOrElse("max_learned", d.maxLearned)),
      maxValenceStep = math.max(0, n.getIntOrElse("max_valence_step", d.maxValenceStep)),
      maxEngagementStep = math.max(0, n.getIntOrElse("max_engagement_step", d.maxEngagementStep)),
      minSemanticScore =
        math.max(0.0, math.min(1.0, n.getDoubleOrElse("min_semantic_score", d.minSemanticScore))),
      decayIdleDays = math.max(1, n.getIntOrElse("decay_idle_days", d.decayIdleDays)),
      suppressTtlDays = math.max(1, n.getIntOrElse("suppress_ttl_days", d.suppressTtlDays)),
      maxPromptChars = math.max(40, n.getIntOrElse("max_prompt_chars", d.maxPromptChars)),
    )
  }

  private def readSocialSettings(topicCardConf: Config): SocialSettings = {
    val d = SocialSettings()
    val n = sub(topicCardConf, "social")
    SocialSettings(
      enabled = n.getBooleanOrElse("enabled", d.enabled),
      maxPromptChars = math.max(40, n.getIntOrElse("max_prompt_chars", d.maxPromptChars)),
      maxMentionedPeople = math.max(0, n.getIntOrElse("max_mentioned_people", d.maxMentionedPeople)),
      maxRelations = math.max(0, n.getIntOrElse("max_relations", d.maxRelations)),
      relationMinEvidence = math.max(1, n.getIntOrElse("relation_min_evidence", d.relationMinEvidence)),
      maxFamiliarityStep = math.max(0, n.getIntOrElse("max_familiarity_step", d.maxFamiliarityStep)),
      maxAffinityStep = math.max(0, n.getIntOrElse("max_affinity_step", d.maxAffinityStep)),
      suppressTtlDays = math.max(1, n.getIntOrElse("suppress_ttl_days", d.suppressTtlDays)),
      aliasMatchTopN = math.max(1, n.getIntOrElse("alias_match_top_n", d.aliasMatchTopN)),
      topicFallbackCards = math.max(0, n.getIntOrElse("topic_fallback_cards", d.topicFallbackCards)),
      consolidateMinFacts = math.max(2, n.getIntOrElse("consolidate_min_facts", d.consolidateMinFacts)),
      impressionIdleDays = math.max(1, n.getIntOrElse("impression_idle_days", d.impressionIdleDays)),
      preferenceIdleDays = math.max(1, n.getIntOrElse("preference_idle_days", d.preferenceIdleDays)),
      addressIdleDays = math.max(1, n.getIntOrElse("address_idle_days", d.addressIdleDays)),
      relationIdleDays = math.max(1, n.getIntOrElse("relation_idle_days", d.relationIdleDays)),
      strongRelationIdleDays =
        math.max(1, n.getIntOrElse("strong_relation_idle_days", d.strongRelationIdleDays)),
      maxFactsPerBucket = math.max(1, n.getIntOrElse("max_facts_per_bucket", d.maxFactsPerBucket)),
      maxAliasesPerPerson =
        math.max(1, n.getIntOrElse("max_aliases_per_person", d.maxAliasesPerPerson)),
    )
  }

  private val DefaultPersona: String =
    "你是群里的机器人，说话要像真人闲聊：短、口语、一次只接一个话题。不要用 markdown，不要列点，不要长篇大论。"

  /**
   * 优先读 `persona_file`（相对 jam_config.conf 所在目录，或绝对路径），
   * 方便长人设放在旁边的 txt 里，避免 HOCON 多行双引号炸解析。
   */
  private[llm] def resolvePersona(conf: Config, jamConfigPath: String = BotConfig.jamConfigFile): String =
    resolveTextFile(conf, "persona_file", "persona", DefaultPersona, jamConfigPath, "llm_chat.chat")

  /**
   * 读可选文本文件；允许空内容（如清空详细设定）。
   * 配置了路径但文件不存在仍报错。
   */
  private[llm] def resolveOptionalTextFile(
    conf: Config,
    fileKey: String,
    inlineKey: String,
    defaultText: String,
    jamConfigPath: String = BotConfig.jamConfigFile,
    scopePrefix: String = "llm_chat",
  ): String = {
    val fileRef = conf.getStringOrElse(fileKey, "").trim
    if (fileRef.nonEmpty) {
      val path = resolvePersonaPath(fileRef, jamConfigPath)
      if (!Files.isRegularFile(path)) {
        throw ParseFailException(s"$scopePrefix.$fileKey 不存在：$path")
      }
      Files.readString(path, StandardCharsets.UTF_8).trim
    } else {
      conf.getStringOrElse(inlineKey, defaultText)
    }
  }

  /**
   * 优先读文件（相对 jam_config.conf 所在目录，或绝对路径）。
   * `LlmChatConfig.reload` 在 `!R` 时调用，因此改文件后再加载即生效。
   */
  private[llm] def resolveTextFile(
    conf: Config,
    fileKey: String,
    inlineKey: String,
    defaultText: String,
    jamConfigPath: String = BotConfig.jamConfigFile,
    scopePrefix: String = "llm_chat",
  ): String = {
    val fileRef = conf.getStringOrElse(fileKey, "").trim
    if (fileRef.nonEmpty) {
      val path = resolvePersonaPath(fileRef, jamConfigPath)
      if (!Files.isRegularFile(path)) {
        throw ParseFailException(s"$scopePrefix.$fileKey 不存在：$path")
      }
      val text = Files.readString(path, StandardCharsets.UTF_8).trim
      if (text.isEmpty) throw ParseFailException(s"$scopePrefix.$fileKey 为空：$path")
      text
    } else {
      conf.getStringOrElse(inlineKey, defaultText)
    }
  }

  private[llm] def resolvePersonaPath(fileRef: String, jamConfigPath: String): Path = {
    val refPath = Paths.get(fileRef)
    if (refPath.isAbsolute) refPath.normalize()
    else {
      val base = Paths.get(jamConfigPath).toAbsolutePath.getParent
      if (base == null) refPath.toAbsolutePath.normalize()
      else base.resolve(fileRef).normalize()
    }
  }

  private def readFocusGroups(focus: Config): List[List[String]] = {
    import scala.jdk.CollectionConverters.*
    if (!focus.hasPath("groups")) Nil
    else
      focus
        .getList("groups")
        .asScala
        .toList
        .flatMap { v =>
          Try(v.unwrapped()).toOption.collect { case list: java.util.List[?] =>
            list.asScala.toList.map(_.toString.trim).filter(_.nonEmpty)
          }
        }
        .filter(_.sizeIs >= 2)
  }
}
