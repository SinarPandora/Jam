package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EventMemorySummarizeSpec extends AnyFlatSpec with Matchers {

  "EventMemorySummarize" should "build prompt with snippets" in {
    val p = EventMemorySummarize.buildPrompt(List("对方：约周五见面", "你：好"))
    p.user should include("约周五见面")
    p.system should include("短摘要")
  }

  it should "accept custom system prompt override" in {
    val p = EventMemorySummarize.buildPrompt(List("对方：约周五"), systemPrompt = "自定义事件规则")
    p.system shouldBe "自定义事件规则"
  }

  it should "sanitize to a single clipped line" in {
    val note = EventMemorySummarize.sanitizeSummary("```\n约周五\n见面\n```", maxChars = 10)
    note should not include "```"
    note.length should be <= 10
  }
}
