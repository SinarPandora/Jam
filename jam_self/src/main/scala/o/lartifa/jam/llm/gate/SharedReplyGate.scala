package o.lartifa.jam.llm.gate

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 冷却与每分钟上限。是否接话由 ReplyJudge 决定，弱相关 / 神经元不再放行。
 */
abstract class SharedReplyGate(
  state: SessionGateState,
  settings: () => GateSettings,
) extends ReplyGate {

  def noteHumanMessage(chat: ChatInfo): Task[Unit] =
    state.noteHuman(chat.serialize).unit

  def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] =
    state.get(chat.serialize).map(s => (s.humanSinceSpoke, s.lastSpokeMs > 0L))

  def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] =
    state.recordSpoke(chat.serialize, nowMs, repliedTo).unit

  def lastReplied(chat: ChatInfo): Task[(Long, Long)] =
    state.get(chat.serialize).map(slot => (slot.lastRepliedSenderId, slot.lastSpokeMs))

  def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] =
    state.get(chat.serialize).map(_.lullSpoken)

  def markLullSpoken(chat: ChatInfo): Task[Unit] =
    state.markLullSpoken(chat.serialize).unit

  def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = {
    val key = chat.serialize
    val cfg = settings()
    state.get(key).flatMap { slot =>
      val decision = GateDecisionLogic.decide(
        settings = cfg,
        slot = GateDecisionLogic.SlotView(slot.lastSpokeMs, slot.spokeTimesMs, slot.humanSinceSpoke),
        nowMs = nowMs,
      )
      decision match {
        case Skip(reason) =>
          ZIO.logInfo(s"发言门禁拦截：群=$key，原因=$reason").as(decision)
        case Engage =>
          ZIO.succeed(decision)
      }
    }
  }
}
