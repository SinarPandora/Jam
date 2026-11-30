package o.lartifa.jam.cool.qq.listener.interactive

import o.lartifa.jam.model.SpecificSender
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 交互式会话监听器
 *
 * Author: sinar
 * 2021/8/19 01:40
 */
object InteractiveSessionListener {
  /**
   * 当存在针对的会话时，触发交互
   *
   * @param event 消息事件
   * @return 当未找到时，返回 true 表示消息由其他监听器继续处理，找到时返回 false
   */
  def blockAndInactiveIfExist(event: ChatMessage): Task[Boolean] =
    ZIO.succeed {
      InteractiveSessionHub.search(SpecificSender(event)) match {
        case Some(session) =>
          session.offer(event)
          false
        case None => true
      }
    }
}
