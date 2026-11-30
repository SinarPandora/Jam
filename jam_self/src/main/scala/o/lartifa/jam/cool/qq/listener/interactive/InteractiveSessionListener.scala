package o.lartifa.jam.cool.qq.listener.interactive

import org.apache.pekko.actor.ActorRef
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.cool.qq.listener.interactive.InteractiveSessionProtocol.Manage
import o.lartifa.jam.model.SpecificSender
import o.lartifa.jam.pool.ThreadPools
import zio.Task

import scala.concurrent.Promise

/**
 * 交互式会话监听器
 *
 * Author: sinar
 * 2021/8/19 01:40
 */
object InteractiveSessionListener {
  private implicit val ec: scala.concurrent.ExecutionContext = ThreadPools.DEFAULT

  /**
   * 当存在针对的会话时，触发交互
   *
   * @param event 消息事件
   * @return 当未找到时，返回 true 表示消息由其他监听器继续处理，找到时返回 false
   */
  def blockAndInactiveIfExist(event: ChatMessage): Task[Boolean] = FutureBridge {
    val promise: Promise[Option[ActorRef]] = Promise()
    manager ! Manage.Search(SpecificSender(event), promise)
    promise.future.map {
      case Some(ref) =>
        ref ! event
        false
      case None => true
    }
  }
}
