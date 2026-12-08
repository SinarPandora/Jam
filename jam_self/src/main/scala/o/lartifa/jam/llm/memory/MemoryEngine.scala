package o.lartifa.jam.llm.memory

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 闲聊「会话工作记忆」端口（现仅话题卡实现）。
 * 做梦不在此端口内；社交座位图由 handlesSocialMemory / bits.socialMemory 注入。
 */
trait MemoryEngine {

  /** 开口用的原文历史条数（滤占位后 take） */
  def dialogueContextSize: Int

  /** 注入 prompt 的事件/话题块（对应 ChatPromptBuilder.eventMemory） */
  def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits]

  /**
   * 带近期原文与当前句的召回（话题卡用；默认回落到无额外上下文版本）。
   */
  def loadForPrompt(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
  ): Task[MemoryPromptBits] =
    loadForPrompt(chat, event)

  /**
   * 带消息历史的召回（话题卡社交座位图用；默认忽略 history）。
   */
  def loadForPrompt(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
    history: Seq[MessageRecord],
  ): Task[MemoryPromptBits] =
    loadForPrompt(chat, event, recentLines, currentText)

  /** 回复发出后观察（攒批写话题卡等） */
  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit]

  /** 旁听入站（默认空实现；话题卡用于攒批写话题卡） */
  def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] = ZIO.unit

  /** true 时闲聊用 bits.socialMemory 注入社交座位图（话题卡为 true） */
  def handlesSocialMemory: Boolean = false

  /**
   * 开口裁判软信号（A 热度 + B 说话人好感 + C 喜好）；默认空。
   * 仅普通群聊 / 静音补话使用，@ / 私聊不注入。
   */
  def buildJudgeHint(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
  ): Task[String] = ZIO.succeed("")
}

final case class MemoryPromptBits(
  eventMemory: String = "",
  eventHeaderOverride: Option[String] = None,
  isRecap: Boolean = false,
  recapMaxTokens: Option[Int] = None,
  recapMaxChars: Option[Int] = None,
  socialMemory: Option[String] = None,
  socialHeaderOverride: Option[String] = None,
  /** 闲聊对话行：有社交首选称呼时用它标说话人 */
  preferredNamesByQQ: Map[Long, String] = Map.empty,
  preferenceMemory: Option[String] = None,
  preferenceHeaderOverride: Option[String] = None,
  netSenseMemory: Option[String] = None,
  netSenseHeaderOverride: Option[String] = None,
)
