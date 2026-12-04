package o.lartifa.jam.llm.gate

import zio.{Ref, UIO}

final case class GateSlot(
  lastSpokeMs: Long = 0L,
  spokeTimesMs: List[Long] = Nil,
  humanSinceSpoke: Int = 0,
  /** 自上次人类消息以来，静音补话是否已用过 */
  lullSpoken: Boolean = false,
  /** 上一次真正发出的回复是在回谁 */
  lastRepliedSenderId: Long = 0L,
)

final class SessionGateState(ref: Ref[Map[String, GateSlot]]) {

  def get(chatKey: String): UIO[GateSlot] =
    ref.get.map(_.getOrElse(chatKey, GateSlot()))

  def noteHuman(chatKey: String): UIO[GateSlot] =
    modify(chatKey)(s => s.copy(humanSinceSpoke = s.humanSinceSpoke + 1, lullSpoken = false))

  def markLullSpoken(chatKey: String): UIO[GateSlot] =
    modify(chatKey)(s => s.copy(lullSpoken = true))

  def recordSpoke(chatKey: String, nowMs: Long, repliedTo: Long): UIO[GateSlot] =
    modify(chatKey) { s =>
      val pruned = (nowMs :: s.spokeTimesMs).filter(_ >= nowMs - 120_000L).take(32)
      GateSlot(
        lastSpokeMs = nowMs,
        spokeTimesMs = pruned,
        humanSinceSpoke = 0,
        // 开口不清掉冷场名额；是否已补过只由 markLullSpoken / 下一条人类消息决定
        lullSpoken = s.lullSpoken,
        lastRepliedSenderId = repliedTo,
      )
    }

  private def modify(chatKey: String)(f: GateSlot => GateSlot): UIO[GateSlot] =
    ref.modify { m =>
      val next = f(m.getOrElse(chatKey, GateSlot()))
      (next, m.updated(chatKey, next))
    }
}

object SessionGateState {
  def make: UIO[SessionGateState] =
    Ref.make(Map.empty[String, GateSlot]).map(new SessionGateState(_))

  lazy val shared: SessionGateState =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make).getOrThrowFiberFailure()
    }
}
