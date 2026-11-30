package o.lartifa.jam.llm

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * Focus 多会话：配置中的会话组共享近期上下文（照 MaiBot Focus 理念自写）。
 * 会话键格式与 ChatInfo.serialize 一致：`private_123` / `group_456`。
 */
object FocusGroups {

  def peersOf(chat: ChatInfo, groups: List[List[String]]): List[ChatInfo] = {
    val key = chat.serialize
    groups
      .find(_.contains(key))
      .toList
      .flatten
      .distinct
      .filterNot(_ == key)
      .flatMap(parseKey)
  }

  def siblingContextBlock(
    chat: ChatInfo,
    groups: List[List[String]],
    perChatLimit: Int,
  ): Task[String] = {
    val peers = peersOf(chat, groups)
    if (peers.isEmpty || perChatLimit <= 0) ZIO.succeed("")
    else
      ZIO
        .foreach(peers) { peer =>
          JamContext.messagePool.lastsForChat(peer, perChatLimit, 1).map { rows =>
            val lines = rows.reverseIterator
              .map(r => s"用户${r.senderId}：${Option(r.message).getOrElse("").replace('\n', ' ').take(120)}")
              .mkString("\n")
            if (lines.isEmpty) None
            else Some(s"[${peer.serialize}]\n$lines")
          }
        }
        .map(_.flatten.mkString("\n\n"))
  }

  private def parseKey(raw: String): Option[ChatInfo] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { s =>
      val idx = s.lastIndexOf('_')
      if (idx <= 0 || idx >= s.length - 1) None
      else {
        val chatType = s.substring(0, idx)
        val idStr = s.substring(idx + 1)
        idStr.toLongOption.map(ChatInfo(chatType, _))
      }
    }
}
