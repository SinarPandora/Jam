package o.lartifa.jam.cool.qq.listener

import o.lartifa.jam.onebot.cq.ForwardExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, ChatMessages}
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 入站前把 `[CQ:forward,id=…]` 展开成可读正文（再进历史 / SXDL / LLM）。
 */
object ForwardMessageExpand {

  def expandIfNeeded(event: ChatMessage): Task[ChatMessage] = {
    val src = Option(event.message).getOrElse("")
    if (!ForwardExpand.containsForward(src)) ZIO.succeed(event)
    else
      ZIO
        .attempt {
          val expanded = ForwardExpand.expand(
            src,
            id => {
              val nodes = JamContext.apiClient.getForwardMsg(id)
              if (nodes.isEmpty) None
              else Some(ForwardExpand.formatNodes(nodes))
            },
          )
          if (expanded == src) event
          else ChatMessages.withMessage(event, expanded)
        }
        .catchAll { err =>
          ZIO
            .logWarning(s"合并转发展开失败，保留原消息：${err.getMessage}")
            .as(event)
        }
  }
}
