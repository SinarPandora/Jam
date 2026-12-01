package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PersonMemoryMergeSpec extends AnyFlatSpec with Matchers {

  "PersonMemoryMerge.buildPrompt" should "keep prior facts and suppress needles" in {
    val p = PersonMemoryMerge.buildPrompt(
      existingLines = List("preference|喜欢猫", "address|master|称对方为⑨姐姐"),
      snippets = List("对方：养了两只猫", "你：哇"),
      suppressNeedles = List("小笼包"),
    )
    p.user should include("喜欢猫")
    p.user should include("⑨姐姐")
    p.user should include("小笼包")
    p.user should include("养了两只猫")
    p.system should include("kind|内容")
  }

  it should "accept custom system prompt override via legacy Option API" in {
    val p = PersonMemoryMerge.buildPromptFromBlob(None, List("对方：喝美式"), systemPrompt = "自定义人物规则")
    p.system shouldBe "自定义人物规则"
  }

  "PersonMemoryMerge.parseFacts" should "parse kind|content and master rows" in {
    val raw =
      """```text
        |preference|喜欢猫
        |address|master|称对方为⑨姐姐
        |# 标题
        |impression|觉得对方聪明
        |```""".stripMargin
    val facts = PersonMemoryMerge.parseFacts(raw)
    facts.map(f => (f.kind, f.source, f.content)) shouldBe List(
      (PersonNoteKinds.Preference, PersonNoteKinds.SourceAuto, "喜欢猫"),
      (PersonNoteKinds.Address, PersonNoteKinds.SourceMaster, "称对方为⑨姐姐"),
      (PersonNoteKinds.Impression, PersonNoteKinds.SourceAuto, "觉得对方聪明"),
    )
  }

  "PersonMemoryMerge.splitBlobToDrafts" should "split legacy blob by lines" in {
    val drafts = PersonMemoryMerge.splitBlobToDrafts("喜欢红茶\n回来后想吃小笼包\n（暂无）")
    drafts.map(_.content) shouldBe List("喜欢红茶", "回来后想吃小笼包")
  }

  "PersonMemoryMerge.sanitizeNote" should "still strip fences via parse" in {
    val note = PersonMemoryMerge.sanitizeNote(
      """```text
        |preference|喜欢猫
        |```""".stripMargin,
      maxChars = 20,
    )
    note should include("喜欢猫")
    note should not include "```"
  }
}
