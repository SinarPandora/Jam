package o.lartifa.jam.cool.qq.listener.interactive

import org.apache.pekko.actor.ActorRef
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.cool.qq.listener.interactive.InteractiveSessionProtocol.Manage
import o.lartifa.jam.model.{CommandExecuteContext, SpecificSender}

import scala.concurrent.{Future, Promise}

/**
 * 交互式指令
 *
 * Author: sinar
 * 2021/8/17 01:56
 */
trait Interactive {
  /**
   * 创建交互
   *
   * @param msgSender 特定发送者
   * @param f         交互函数
   * @return 交互 Session 引用
   */
  def interact(msgSender: SpecificSender)(f: InteractiveFunction): Future[ActorRef] = {
    val promise: Promise[ActorRef] = Promise()
    manager ! Manage.Register(msgSender, f, promise)
    promise.future
  }

  /**
   * 创建交互
   *
   * @param f       交互函数
   * @param context 指令执行上下文
   * @return 交互 Session 引用
   */
  def interact(f: InteractiveFunction)(implicit context: CommandExecuteContext): Future[ActorRef] = {
    this.interact(context.msgSender)(f)
  }
}

object Interactive extends Interactive {
  /**
   * 为消息对象创建并开启交互模式
   */
  implicit class InteractiveHelper(event: ChatMessage) {
    /**
     * 创建交互
     *
     * @param f 交互函数
     * @return 交互 Session 引用
     */
    def interact(f: InteractiveFunction): Future[ActorRef] = Interactive.interact(SpecificSender(event))(f)
  }
}
