package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PersonMemoryMergeSpec extends AnyFlatSpec with Matchers {

  "PersonMemoryMerge.buildPrompt" should "keep prior note and snippets in user block" in {
    val p = PersonMemoryMerge.buildPrompt(Some("喜欢猫"), List("对方：养了两只猫", "你：哇"))
    p.user should include("喜欢猫")
    p.user should include("养了两只猫")
    p.system should include("不要丢掉主人原先写明的事实")
    p.system should include("一次性玩梗")
  }

  it should "accept custom system prompt override" in {
    val p = PersonMemoryMerge.buildPrompt(None, List("对方：喝美式"), systemPrompt = "自定义人物规则")
    p.system shouldBe "自定义人物规则"
  }

  "PersonMemoryMerge.sanitizeNote" should "strip fences and clip length" in {
    val raw =
      """```text
        |喜欢猫
        |# 标题
        |住在上海
        |```""".stripMargin
    val note = PersonMemoryMerge.sanitizeNote(raw, maxChars = 20)
    note should not include "```"
    note should not include "#"
    note.length should be <= 20
    note should include("喜欢猫")
  }
}
