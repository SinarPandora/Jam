package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.{PublicCommandResult, PublicEverywhereCommand}
import o.lartifa.jam.llm.{ChatFallbackService, LlmChatConfig, LlmChatSessionGate}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 群友也能用的闲聊 bang 指令。
 */
object LlmPublicCommands {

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
          .attempt(LlmChatConfig.config)
          .map { c =>
            if (!c.enabled || c.apiKey.isBlank)
              PublicCommandResult.ReplyNow("闲聊还没配好")
            else if (!LlmChatSessionGate.isAllowed(ChatInfo(chat)))
              PublicCommandResult.ReplyNow("本会话还没开闲聊")
            else
              PublicCommandResult.AfterRecord { recorded =>
                ChatFallbackService.shared.replyAsk(recorded, question)
              }
          }
          .catchAll(_ => ZIO.succeed(PublicCommandResult.ReplyNow("闲聊还没配好")))
    }
  }
}
