package o.lartifa.jam.llm.gate

import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class WakeActiveWindowSpec extends AnyFlatSpec with Matchers {

  private val settings = GateSettings(wakeActiveWindowMs = 60_000L)

  "WakeActiveWindowLogic" should "be Absent / Awake / Expired" in {
    WakeActiveWindowLogic.decide(settings, None, 1_000L) shouldBe WakeActiveWindowLogic.Absent
    val w = WakeActiveWindowLogic.WakeWindow(armedAtMs = 1_000L)
    WakeActiveWindowLogic.decide(settings, Some(w), 30_000L) shouldBe WakeActiveWindowLogic.Awake
    WakeActiveWindowLogic.decide(settings, Some(w), 61_000L) shouldBe WakeActiveWindowLogic.Expired
  }

  it should "default to 20 minutes and treat 0 as disabled" in {
    WakeActiveWindowLogic.DefaultWakeMs shouldBe 1_200_000L
    val off = settings.copy(wakeActiveWindowMs = 0L)
    WakeActiveWindowLogic.isEnabled(off) shouldBe false
    WakeActiveWindowLogic.decide(off, Some(WakeActiveWindowLogic.WakeWindow(1L)), 2L) shouldBe
      WakeActiveWindowLogic.Expired
  }

  "WakeActiveWindow" should "arm, stay awake, expire, and clear" in {
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    val key = "group_221"
    TestSupport.runZio(wake.arm(key, 1_000L))
    TestSupport.runZio(wake.checkAwake(key, settings, 2_000L)) shouldBe true
    TestSupport.runZio(wake.checkAwake(key, settings, 61_000L)) shouldBe false
    TestSupport.runZio(wake.current(key)) shouldBe None

    TestSupport.runZio(wake.arm(key, 100_000L))
    TestSupport.runZio(wake.checkAwake(key, settings, 101_000L)) shouldBe true
    TestSupport.runZio(wake.clear(key))
    TestSupport.runZio(wake.checkAwake(key, settings, 101_500L)) shouldBe false
  }
}
