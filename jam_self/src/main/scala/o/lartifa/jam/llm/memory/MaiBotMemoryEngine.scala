package o.lartifa.jam.llm.memory

import o.lartifa.jam.llm.{EventMemoryService, LlmChatConfig}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.Task

/**
 * 现网 MaiBot 风格：长原文窗 + 事件摘要攒批注入。
 */
final class MaiBotMemoryEngine(
  events: EventMemoryService = EventMemoryService.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
) extends MemoryEngine {

  def dialogueContextSize: Int = math.max(1, cfg().contextSize)

  def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
    events.loadForPrompt(chat).map(MemoryPromptBits(_))

  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
    events.observeAfterReply(event, userText, botReply)
}

object MaiBotMemoryEngine {
  val shared: MaiBotMemoryEngine = new MaiBotMemoryEngine()
}
