package o.lartifa.jam.llm.memory

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.Task

/**
 * 闲聊「会话工作记忆」引擎端口：互斥可替换（mai_bot | neuron）。
 * 人物笔记 / 做梦不在此端口内。
 */
trait MemoryEngine {

  /** 开口用的原文历史条数（滤占位后 take） */
  def dialogueContextSize: Int

  /** 注入 prompt 的事件/话题块（对应 ChatPromptBuilder.eventMemory） */
  def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits]

  /** 回复发出后观察（攒批摘要 / 神经元激活等） */
  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit]
}

final case class MemoryPromptBits(eventMemory: String = "")
