package o.lartifa.jam.cool.qq.listener.interactive

import o.lartifa.jam.cool.qq.listener.QMessageListener
import o.lartifa.jam.cool.qq.listener.interactive.InteractiveSession.Break
import o.lartifa.jam.model.SpecificSender
import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.stream.ZStream
import zio.{Fiber, Queue, ZIO}

import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.{Level, Logger}

/**
 * 交互式会话（#43：Queue + Fiber，不再是 Pekko Actor）
 *
 * Author: sinar
 * 2021/8/17 00:15
 */
class InteractiveSession private (
  f: InteractiveFunction,
  val msgSender: SpecificSender,
  private val inbox: Queue[ChatMessage],
) {
  private val released = new AtomicBoolean(false)
  @volatile private var fiber: Fiber.Runtime[Throwable, Long] = _
  private val jul = Logger.getLogger(classOf[InteractiveSession].getName)

  private def warn(msg: String): Unit = jul.log(Level.WARNING, msg)

  private def debug(msg: String): Unit = jul.log(Level.FINE, msg)

  private[interactive] def start(): Unit = {
    fiber = ZioRuntime.forkDaemon {
      ZStream.fromQueue(inbox).mapZIO { event =>
        ZIO.attempt {
          try f(this, event)
          catch {
            case Break => // 只是跳过
          }
        }.catchAll { err =>
          ZIO.succeed(warn(s"交互会话处理失败：$err，类型：${err.getClass.getName}，$msgSender"))
        }
      }.runCount
    }
  }

  /** 投递一条消息到会话邮箱 */
  def offer(event: ChatMessage): Unit = {
    if (!released.get()) {
      ZioRuntime.forkDaemon(inbox.offer(event).unit)
    }
  }

  /**
   * 释放会话
   */
  def release(): Unit = {
    if (released.compareAndSet(false, true)) {
      InteractiveSessionHub.unregister(msgSender, this)
      ZioRuntime.forkDaemon {
        inbox.shutdown *> Option(fiber).map(_.interrupt).getOrElse(ZIO.unit).unit
      }
      debug(s"会话已销毁：$msgSender")
    } else {
      warn(s"该会话被重复注销：${msgSender.toString}")
    }
  }

  /** 强制停止（被新会话顶替时） */
  private[interactive] def forceStop(): Unit = {
    if (released.compareAndSet(false, true)) {
      ZioRuntime.forkDaemon {
        inbox.shutdown *> Option(fiber).map(_.interrupt).getOrElse(ZIO.unit).unit
      }
    }
  }

  /**
   * 跳过后续逻辑
   * * 用于代替 Actor 正常逻辑中无法使用的 return 中断
   */
  def break[T](): T = throw Break

  /**
   * 继续处理消息事件
   * * 将消息事件传递给消息监听器，继续进行 SXDL 捕获
   *
   * @param event 消息事件
   */
  def continue(event: ChatMessage): Unit = {
    QMessageListener.processMessage(event)
  }
}

object InteractiveSession {
  case object Break extends RuntimeException("不需要处理，只是一个占位符")

  private[interactive] def create(f: InteractiveFunction, msgSender: SpecificSender): InteractiveSession = {
    val inbox = ZioRuntime.run(Queue.unbounded[ChatMessage])
    new InteractiveSession(f, msgSender, inbox)
  }
}
