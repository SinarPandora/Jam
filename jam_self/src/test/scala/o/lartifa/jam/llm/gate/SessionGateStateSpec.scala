package o.lartifa.jam.llm.gate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Runtime, Unsafe}

class SessionGateStateSpec extends AnyFlatSpec with Matchers {

  private def run[A](io: zio.UIO[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(io).getOrThrowFiberFailure()
    }

  "SessionGateState" should "count humans and reset on spoke" in {
    val st = run(SessionGateState.make)
    run(st.noteHuman("g1"))
    run(st.noteHuman("g1"))
    val mid = run(st.get("g1"))
    mid.humanSinceSpoke shouldBe 2
    run(st.recordSpoke("g1", 1000L, repliedTo = 42L))
    val after = run(st.get("g1"))
    after.humanSinceSpoke shouldBe 0
    after.lastSpokeMs shouldBe 1000L
    after.spokeTimesMs.head shouldBe 1000L
    after.lastRepliedSenderId shouldBe 42L
  }

  it should "allow one lull follow-up until the next human message" in {
    val st = run(SessionGateState.make)
    run(st.markLullSpoken("g1"))
    run(st.get("g1")).lullSpoken shouldBe true
    run(st.noteHuman("g1"))
    run(st.get("g1")).lullSpoken shouldBe false
  }

  it should "keep lullSpoken across recordSpoke so Bot opening does not free the slot" in {
    val st = run(SessionGateState.make)
    run(st.markLullSpoken("g1"))
    run(st.recordSpoke("g1", 2000L, repliedTo = 7L))
    val after = run(st.get("g1"))
    after.lullSpoken shouldBe true
    after.lastSpokeMs shouldBe 2000L
    after.lastRepliedSenderId shouldBe 7L
  }
}
