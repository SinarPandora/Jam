package o.lartifa.jam.llm

import o.lartifa.jam.model.ChatInfo
import zio.Task

/**
 * Focus 多会话：配置中的会话组（照 MaiBot Focus 理念自写）。
 * 会话键格式与 ChatInfo.serialize 一致：`private_123` / `group_456`。
 */
object FocusGroups {

  def peersOf(chat: ChatInfo, groups: List[List[String]]): List[ChatInfo] =
    membersOf(chat, groups).filterNot(_ == chat)

  /** 含自身的完整成员列表；不在任何组则 Nil */
  def membersOf(chat: ChatInfo, groups: List[List[String]]): List[ChatInfo] = {
    val key = chat.serialize
    groups
      .find(_.contains(key))
      .toList
      .flatten
      .distinct
      .flatMap(ChatInfo.parseKey)
  }

  /** 组级防抖键：成员排序后拼接 */
  def scopeKey(members: List[ChatInfo]): String =
    "focus:" + members.map(_.serialize).sorted.mkString("|")

  def siblingContextBlock(
    chat: ChatInfo,
    groups: List[List[String]],
    perChatLimit: Int,
  ): Task[String] = {
    val peers = peersOf(chat, groups)
    if (peers.isEmpty || perChatLimit <= 0) zio.ZIO.succeed("")
    else FocusCoplan.gatherMemberContext(peers, perChatLimit)
  }
}
