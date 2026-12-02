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

  "PersonMemoryMerge.isBotGlobalMisattribution" should "catch master/admin facts wrongly hung on a speaker" in {
    PersonMemoryMerge.isBotGlobalMisattribution("对方常以“花匠”称呼我的主人。") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("对方常以“花匠”称呼我的主人（管理员），这是固定约定。") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("花匠是你的管理员") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("喜欢喝美式") shouldBe false
    PersonMemoryMerge.isBotGlobalMisattribution("称对方为⑨姐姐") shouldBe false
  }

  "PersonMemoryMerge.parseFacts" should "keep more than eight rows when present" in {
    val raw = (1 to 12).map(i => s"preference|条目$i").mkString("\n")
    PersonMemoryMerge.parseFacts(raw).map(_.content) shouldBe (1 to 12).map(i => s"条目$i").toList
  }

  "PersonMemoryMerge.parseFacts" should "drop auto bot-global misattribution rows" in {
    val facts = PersonMemoryMerge.parseFacts(
      """preference|喜欢猫
        |preference|对方常以“花匠”称呼我的主人
        |address|master|称对方为⑨姐姐""".stripMargin,
    )
    facts.map(_.content) shouldBe List("喜欢猫", "称对方为⑨姐姐")
    facts.find(_.content.contains("⑨姐姐")).map(_.source) shouldBe Some(PersonNoteKinds.SourceMaster)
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
