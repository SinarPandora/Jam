package o.lartifa.jam.cool.qq.listener.posthandle

import o.lartifa.jam.llm.ChatFallbackService
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.Task

/**
 * SXDL 未捕获消息时触发 LLM 闲聊兜底。
 */
object LlmChatFallbackTask extends PostUnProcessedHandleTask("LLM闲聊") {
  override def execute(event: ChatMessage): Task[Unit] =
    ChatFallbackService.shared.maybeReply(event)
}
