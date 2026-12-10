package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.{PublicCommandResult, PublicEverywhereCommand}
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.llm.{ChatFallbackService, LLMChatConfig, LLMChatSessionGate}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 群友也能用的闲聊 bang 指令。
 */
object LLMPublicCommands {

  def commands: List[PublicEverywhereCommand] = List(Ask)

  private object Ask extends PublicEverywhereCommand("ask") {
    override def run(
      chat: ChatMessage,
      command: String,
      args: List[String],
    ): Task[PublicCommandResult] = {
      val question = args.mkString(" ").trim
      if (question.isEmpty)
        ZIO.succeed(PublicCommandResult.ReplyNow("用法：！ask 你的问题"))
      else
        ZIO
          .attempt(LLMChatConfig.config)
          .map { c =>
            if (!c.enabled || c.apiKey.isBlank)
              PublicCommandResult.ReplyNow("闲聊还没配好")
            else if (!LLMChatSessionGate.isAllowed(ChatInfo(chat)))
              PublicCommandResult.ReplyNow("本会话还没开闲聊")
            else
              PublicCommandResult.AfterRecord { recorded =>
                ChatFallbackService.shared.replyAsk(recorded, question)
              }
          }
          .orLogDefault("公开提问读取闲聊配置失败", PublicCommandResult.ReplyNow("闲聊还没配好"))
    }
  }
}
