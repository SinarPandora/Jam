package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyJudge.Verdict
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** 刀 1：结果类型与立刻回 Skip 改写策略（尚未接到 ChatFallbackService）。 */
class ReplyDecisionSpec extends AnyFlatSpec with Matchers {

  "ReplyDecision.effectiveImmediateVerdict" should "drop NameOnly Skip" in {
    ReplyDecision.effectiveImmediateVerdict(
      ChatFallbackService.ImmediateKind.NameOnly,
      Verdict.Skip,
    ) shouldBe None
  }

  it should "rewrite Direct Skip to Short" in {
    ReplyDecision.effectiveImmediateVerdict(
      ChatFallbackService.ImmediateKind.Direct,
      Verdict.Skip,
    ) shouldBe Some(Verdict.Short)
  }

  it should "keep Short and Deep on NameOnly and Direct" in {
    ReplyDecision.effectiveImmediateVerdict(
      ChatFallbackService.ImmediateKind.NameOnly,
      Verdict.Short,
    ) shouldBe Some(Verdict.Short)
    ReplyDecision.effectiveImmediateVerdict(
      ChatFallbackService.ImmediateKind.Direct,
      Verdict.Deep,
    ) shouldBe Some(Verdict.Deep)
  }

  "ReplyDecision memory-hint flags" should "match current ChatFallback order" in {
    ReplyDecision.attachMemoryHintOnImmediate shouldBe false
    ReplyDecision.attachMemoryHintOnNormal shouldBe true
    ReplyDecision.attachMemoryHintOnLull shouldBe true
    ReplyDecision.attachMemoryHintOnInterjection shouldBe true
  }
}
