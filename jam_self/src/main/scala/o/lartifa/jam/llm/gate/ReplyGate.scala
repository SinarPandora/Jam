package o.lartifa.jam.llm.gate

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.Task

sealed trait GateDecision
case object Engage extends GateDecision
final case class Skip(reason: String) extends GateDecision

/**
 * 闲聊开口门禁（随 memory.engine 切换）。SXDL 路径不走此端口。
 */
trait ReplyGate {

  def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision]

  def recordSpoke(chat: ChatInfo, nowMs: Long): Task[Unit]

  /** 非立即入站计入「自上次开口以来的人类消息」 */
  def noteHumanMessage(chat: ChatInfo): Task[Unit]
}
