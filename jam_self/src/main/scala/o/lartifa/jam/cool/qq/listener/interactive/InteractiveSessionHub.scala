package o.lartifa.jam.cool.qq.listener.interactive

import o.lartifa.jam.model.SpecificSender

import java.util.concurrent.ConcurrentHashMap
import java.util.logging.{Level, Logger}

/**
 * 交互式会话中枢（#43：替换 InteractiveSessionManager Actor）
 *
 * Author: sinar
 * 2026/11/30
 */
object InteractiveSessionHub {
  private val sessions = new ConcurrentHashMap[SpecificSender, InteractiveSession]()
  private val jul = Logger.getLogger(getClass.getName)

  private def debug(msg: String): Unit = jul.log(Level.FINE, msg)

  /**
   * 注册会话；若同发送者已有会话则强制停止旧的
   */
  def register(msgSender: SpecificSender, f: InteractiveFunction): InteractiveSession = {
    val session = InteractiveSession.create(f, msgSender)
    val old = sessions.put(msgSender, session)
    if (old != null) {
      old.forceStop()
      debug(s"已尝试停止旧的交互会话：$msgSender")
    }
    session.start()
    debug(s"已注册交互会话：$msgSender")
    session
  }

  def search(msgSender: SpecificSender): Option[InteractiveSession] =
    Option(sessions.get(msgSender))

  /**
   * 仅当 map 中仍是同一实例时移除
   */
  def unregister(msgSender: SpecificSender, session: InteractiveSession): Unit = {
    sessions.computeIfPresent(msgSender, (_, cur) => if (cur eq session) null else cur)
  }
}
