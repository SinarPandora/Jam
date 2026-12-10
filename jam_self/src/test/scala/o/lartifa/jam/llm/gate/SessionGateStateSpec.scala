package o.lartifa.jam.llm.gate

import o.lartifa.jam.testing.TestSupport

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SessionGateStateSpec extends AnyFlatSpec with Matchers {



  "SessionGateState" should "count humans and reset on spoke" in {
    val st = TestSupport.runZio(SessionGateState.make)
    TestSupport.runZio(st.noteHuman("g1"))
    TestSupport.runZio(st.noteHuman("g1"))
    val mid = TestSupport.runZio(st.get("g1"))
    mid.humanSinceSpoke shouldBe 2
    TestSupport.runZio(st.recordSpoke("g1", 1000L, repliedTo = 42L))
    val after = TestSupport.runZio(st.get("g1"))
    after.humanSinceSpoke shouldBe 0
    after.lastSpokeMs shouldBe 1000L
    after.spokeTimesMs.head shouldBe 1000L
    after.lastRepliedSenderId shouldBe 42L
  }

  it should "allow one lull follow-up until the next human message" in {
    val st = TestSupport.runZio(SessionGateState.make)
    TestSupport.runZio(st.markLullSpoken("g1"))
    TestSupport.runZio(st.get("g1")).lullSpoken shouldBe true
    TestSupport.runZio(st.noteHuman("g1"))
    TestSupport.runZio(st.get("g1")).lullSpoken shouldBe false
  }

  it should "keep lullSpoken across recordSpoke so Bot opening does not free the slot" in {
    val st = TestSupport.runZio(SessionGateState.make)
    TestSupport.runZio(st.markLullSpoken("g1"))
    TestSupport.runZio(st.recordSpoke("g1", 2000L, repliedTo = 7L))
    val after = TestSupport.runZio(st.get("g1"))
    after.lullSpoken shouldBe true
    after.lastSpokeMs shouldBe 2000L
    after.lastRepliedSenderId shouldBe 7L
  }
}
