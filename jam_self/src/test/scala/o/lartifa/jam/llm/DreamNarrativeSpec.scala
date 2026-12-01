package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class DreamNarrativeSpec extends AnyFlatSpec with Matchers {

  "DreamNarrative" should "include maintenance lines in user prompt" in {
    val p = DreamNarrative.buildPrompt(List("group_1：约周五见面"))
    p.user should include("约周五见面")
    p.system should include("第一人称短梦")
  }

  it should "accept custom system prompt override" in {
    val p = DreamNarrative.buildPrompt(List("group_1：散步"), systemPrompt = "自定义梦境规则")
    p.system shouldBe "自定义梦境规则"
  }

  it should "sanitize dream text" in {
    val d = DreamNarrative.sanitizeDream("```\n梦见猫\n```", maxChars = 20)
    d shouldBe "梦见猫"
  }
}
