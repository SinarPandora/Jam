package o.lartifa.jam.llm.gate

import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 冷却 / 速率 / 沉默 / 弱相关共用；子类可加 neuron 强相关。
 */
abstract class SharedReplyGate(
  state: SessionGateState,
  settings: () => GateSettings,
) extends ReplyGate {

  protected def neuronRelevant(event: ChatMessage, chat: ChatInfo): Task[Boolean] =
    ZIO.succeed(false)

  def noteHumanMessage(chat: ChatInfo): Task[Unit] =
    state.noteHuman(chat.serialize).unit

  def recordSpoke(chat: ChatInfo, nowMs: Long): Task[Unit] =
    state.recordSpoke(chat.serialize, nowMs).unit

  def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = {
    val key = chat.serialize
    val cfg = settings()
    for {
      slot <- state.get(key)
      lastWasBot <- lastMessageWasBot(event)
      weak = WeakRelevance.isRelevant(event.message, lastWasBot)
      neuron <-
        if (cfg.useNeuronRelevance) neuronRelevant(event, chat)
        else ZIO.succeed(false)
    } yield GateDecisionLogic.decide(
      settings = cfg,
      slot = GateDecisionLogic.SlotView(slot.lastSpokeMs, slot.spokeTimesMs, slot.humanSinceSpoke),
      nowMs = nowMs,
      weakHit = weak,
      neuronHit = neuron,
    )
  }

  private def lastMessageWasBot(event: ChatMessage): Task[Boolean] =
    JamContext.messagePool
      .last(event, 1)
      .map {
        case Some(r) => r.senderId == event.selfId && r.messageId != -1L
        case None    => false
      }
      .catchAll(_ => ZIO.succeed(false))
}
