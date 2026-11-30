package o.lartifa.jam.cool.qq.listener.interactive

import o.lartifa.jam.model.{CommandExecuteContext, SpecificSender}
import o.lartifa.jam.onebot.domain.ChatMessage

import scala.concurrent.Future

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
   * @return 交互 Session
   */
  def interact(msgSender: SpecificSender)(f: InteractiveFunction): Future[InteractiveSession] =
    Future.successful(InteractiveSessionHub.register(msgSender, f))

  /**
   * 创建交互
   *
   * @param f       交互函数
   * @param context 指令执行上下文
   * @return 交互 Session
   */
  def interact(f: InteractiveFunction)(implicit context: CommandExecuteContext): Future[InteractiveSession] =
    this.interact(context.msgSender)(f)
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
     * @return 交互 Session
     */
    def interact(f: InteractiveFunction): Future[InteractiveSession] =
      Interactive.interact(SpecificSender(event))(f)
  }
}
