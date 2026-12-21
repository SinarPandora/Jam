package o.lartifa.jam.llm.gate

import o.lartifa.jam.testing.TestSupport

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TopicShiftSilenceSpec extends AnyFlatSpec with Matchers {



  private val settings = GateSettings(
    cooldownMs = 8000L,
    maxRepliesPerMin = 4,
    topicShiftQuietMessages = 3,
    topicShiftQuietMs = 45_000L,
  )

  "TopicShiftSilenceLogic" should "be Clear when no silence window exists" in {
    TopicShiftSilenceLogic.decide(settings, None, nowMs = 10_000L) shouldBe TopicShiftSilenceLogic.Clear
  }

  it should "stay Silent until message count or time threshold is reached (whichever comes first)" in {
    val w = TopicShiftSilenceLogic.SilenceWindow("周末去爬山", armedAtMs = 1_000L, seenHumanMessages = 2)
    val res = TopicShiftSilenceLogic.decide(settings, Some(w), nowMs = 31_000L)
    res shouldBe a[TopicShiftSilenceLogic.Silent]

    // 条数先到（时间还没到 45s）
    TopicShiftSilenceLogic.decide(
      settings,
      Some(w.copy(seenHumanMessages = 3)),
      nowMs = 10_000L,
    ) shouldBe TopicShiftSilenceLogic.Expired

    // 时间先到（条数还没到 3 条）
    TopicShiftSilenceLogic.decide(
      settings,
      Some(w.copy(seenHumanMessages = 1)),
      nowMs = 46_000L,
    ) shouldBe TopicShiftSilenceLogic.Expired
  }

  it should "expire immediately when both thresholds are disabled" in {
    val disabled = settings.copy(topicShiftQuietMessages = 0, topicShiftQuietMs = 0L)
    val w = TopicShiftSilenceLogic.SilenceWindow("新话题", armedAtMs = 1_000L, seenHumanMessages = 0)
    TopicShiftSilenceLogic.decide(disabled, Some(w), nowMs = 2_000L) shouldBe TopicShiftSilenceLogic.Expired
  }

  "TopicShiftSilence" should "arm, count human messages, expire on threshold, and break on command" in {
    val tracker = TestSupport.runZio(TopicShiftSilence.make)
    val chatKey = "group_9701"
    TestSupport.runZio(tracker.arm(chatKey, "换题聊游戏", nowMs = 1_000L))
    TestSupport.runZio(tracker.noteHumanMessage(chatKey))
    TestSupport.runZio(tracker.check(chatKey, settings, nowMs = 2_000L)) shouldBe a[Skip]

    TestSupport.runZio(tracker.noteHumanMessage(chatKey))
    TestSupport.runZio(tracker.check(chatKey, settings, nowMs = 3_000L)) shouldBe a[Skip]

    // 第 3 条人类消息到达：先到为准解除静默并清理状态
    TestSupport.runZio(tracker.noteHumanMessage(chatKey))
    TestSupport.runZio(tracker.check(chatKey, settings, nowMs = 4_000L)) shouldBe Engage
    TestSupport.runZio(tracker.current(chatKey)) shouldBe None

    // 被 @ / 叫名直接破静默
    TestSupport.runZio(tracker.arm(chatKey, "又换题", nowMs = 10_000L))
    TestSupport.runZio(tracker.noteHumanMessage(chatKey))
    TestSupport.runZio(tracker.check(chatKey, settings, nowMs = 11_000L)) shouldBe a[Skip]
    TestSupport.runZio(tracker.breakSilence(chatKey))
    TestSupport.runZio(tracker.check(chatKey, settings, nowMs = 11_500L)) shouldBe Engage
  }

  it should "return the removed window from breakSilenceGet only when active" in {
    val tracker = TestSupport.runZio(TopicShiftSilence.make)
    val chatKey = "group_9702"
    TestSupport.runZio(tracker.breakSilenceGet(chatKey)) shouldBe None
    TestSupport.runZio(tracker.arm(chatKey, "新话题", nowMs = 1_000L))
    TestSupport.runZio(tracker.noteHumanMessage(chatKey))
    val removed = TestSupport.runZio(tracker.breakSilenceGet(chatKey))
    removed.map(_.topicTitle) shouldBe Some("新话题")
    removed.map(_.seenHumanMessages) shouldBe Some(1)
    TestSupport.runZio(tracker.breakSilenceGet(chatKey)) shouldBe None
  }
}
