package o.lartifa.jam.cool.qq.listener

import o.lartifa.jam.common.config.{BotConfig, JamConfig}
import o.lartifa.jam.llm.{LLMChatConfig, LLMChatSessionGate}
import o.lartifa.jam.llm.memory.topic_card.TopicCardMemoryEngine
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.onebot.domain.{ChatMessage, PrivateMessage}
import zio.{Task, ZIO}

import scala.util.Random

/**
 * 睡觉时仍记下群消息并旁听；不闲聊。私聊或群里 @ 仍回梦话。
 */
object SleepingStateListener {
  private def balderdash: List[String] = JamConfig.config.balderdash
  private lazy val atMyself: String = Cq.At(BotConfig.qID).toCq

  def listen(eventMessage: ChatMessage): Task[Unit] =
    listen(
      eventMessage,
      QMessageListener.recordMessage,
      observeIfAllowed,
      replyDreamIfNeeded,
    )

  private[jam] def listen(
    eventMessage: ChatMessage,
    record: ChatMessage => Task[Boolean],
    observe: ChatMessage => Task[Unit],
    replyDream: ChatMessage => Task[Unit],
  ): Task[Unit] =
    if (JamContextInitLocked() || !BanList.isAllowed(eventMessage)) ZIO.unit
    else
      ForwardMessageExpand.expandIfNeeded(eventMessage).flatMap { expanded =>
        record(expanded).flatMap {
          case false => ZIO.unit
          case true =>
            observe(expanded).catchAll { err =>
              ZIO.logDebug(s"睡眠旁听失败：${err.getMessage}")
            } *> replyDream(expanded)
        }
      }

  private def observeIfAllowed(event: ChatMessage): Task[Unit] = {
    val chat = ChatInfo(event)
    val c = LLMChatConfig.config
    if (!c.enabled || !LLMChatSessionGate.isAllowed(chat)) ZIO.unit
    else
      TopicCardMemoryEngine.shared
        .observeIncoming(event, Option(event.message).getOrElse(""))
        .forkDaemon
        .unit
  }

  private def replyDreamIfNeeded(eventMessage: ChatMessage): Task[Unit] =
    ZIO.attempt {
      val lines = balderdash
      if (lines.nonEmpty &&
          (eventMessage.isInstanceOf[PrivateMessage] || eventMessage.message.contains(atMyself))) {
        eventMessage.reply(lines(Random.nextInt(lines.size)))
      }
    }.unit

  private def JamContextInitLocked(): Boolean =
    o.lartifa.jam.pool.JamContext.initLock.get()
}
