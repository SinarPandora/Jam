package o.lartifa.jam.llm

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import scala.collection.mutable

/**
 * 闲聊按会话开关：默认全关，仅白名单内会话会走 LLM（防多群 Token 爆炸）。
 * 持久化键与 BanList 同套路，落在全局变量作用域。
 */
object LlmChatSessionGate {

  val PersistKey: String = "Llm_Chat_Allow_List"

  private val allowed: mutable.Set[String] = mutable.Set.empty

  def load(): Task[Unit] =
    JamContext.variablePool
      .getOrElseUpdate(PersistKey, "")
      .map { raw =>
        allowed.clear()
        allowed.addAll(parsePersisted(raw))
        JamContext.loggerFactory.get().system.log(s"闲聊会话白名单已加载：${allowed.size} 个")
      }

  def isAllowed(chat: ChatInfo): Boolean =
    allowed.contains(chat.serialize)

  def enable(chat: ChatInfo): Task[Unit] =
    ZIO.attempt(allowed.add(chat.serialize)).unit *> persist()

  def disable(chat: ChatInfo): Task[Unit] =
    ZIO.attempt(allowed.remove(chat.serialize)).unit *> persist()

  def snapshot: List[String] =
    allowed.toList.sorted

  /** 测试 / 解析持久化串 */
  def parsePersisted(raw: String): Set[String] =
    Option(raw).toList
      .flatMap(_.split(',').iterator.map(_.trim).filter(_.nonEmpty).toList)
      .toSet

  private def persist(): Task[Unit] =
    JamContext.variablePool.updateOrElseSet(PersistKey, allowed.toList.sorted.mkString(",")).unit
}
