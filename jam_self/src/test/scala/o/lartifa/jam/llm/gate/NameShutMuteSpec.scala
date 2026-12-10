package o.lartifa.jam.llm.gate

import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NameShutMuteSpec extends AnyFlatSpec with Matchers {

  private val settings = GateSettings(
    nameShutMuteMs = 60_000L,
    nameShutMutePhrases = List("闭嘴", "别说了"),
    nameShutMuteAck = "好",
  )

  "NameShutMuteLogic" should "match tightened shut phrases and ignore bare 停" in {
    NameShutMuteLogic.matchesShutPhrase("艾尔菲斯闭嘴", settings) shouldBe true
    NameShutMuteLogic.matchesShutPhrase("艾尔菲斯别说了啦", settings) shouldBe true
    NameShutMuteLogic.matchesShutPhrase("艾尔菲斯停下", settings) shouldBe false
    NameShutMuteLogic.matchesShutPhrase("不用你管", settings) shouldBe false
  }

  it should "be Clear when no window, Silent while armed, Expired after muteMs" in {
    NameShutMuteLogic.decide(settings, None, 1_000L) shouldBe NameShutMuteLogic.Clear
    val w = NameShutMuteLogic.MuteWindow(armedAtMs = 1_000L)
    NameShutMuteLogic.decide(settings, Some(w), 30_000L) shouldBe a[NameShutMuteLogic.Silent]
    NameShutMuteLogic.decide(settings, Some(w), 61_000L) shouldBe NameShutMuteLogic.Expired
  }

  it should "treat muteMs=0 as disabled" in {
    val off = settings.copy(nameShutMuteMs = 0L)
    NameShutMuteLogic.isEnabled(off) shouldBe false
    NameShutMuteLogic.decide(off, Some(NameShutMuteLogic.MuteWindow(1L)), 2L) shouldBe
      NameShutMuteLogic.Expired
  }

  "NameShutMute" should "arm, block, expire, and break on command" in {
    val mute = TestSupport.runZio(NameShutMute.make)
    val key = "group_221"
    TestSupport.runZio(mute.arm(key, 1_000L))
    TestSupport.runZio(mute.check(key, settings, 2_000L)) shouldBe a[Skip]
    TestSupport.runZio(mute.check(key, settings, 61_000L)) shouldBe Engage
    TestSupport.runZio(mute.current(key)) shouldBe None

    TestSupport.runZio(mute.arm(key, 100_000L))
    TestSupport.runZio(mute.check(key, settings, 101_000L)) shouldBe a[Skip]
    TestSupport.runZio(mute.breakSilence(key))
    TestSupport.runZio(mute.check(key, settings, 101_500L)) shouldBe Engage
  }
}
