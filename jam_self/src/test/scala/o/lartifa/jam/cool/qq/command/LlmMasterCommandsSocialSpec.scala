package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.LlmMasterCommands.ImpressionEdit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmMasterCommandsSocialSpec extends AnyFlatSpec with Matchers {

  "LlmMasterCommands.parseQq" should "accept raw qq and CQ:at with or without extra params" in {
    LlmMasterCommands.parseQq("123456") shouldBe Some(123456L)
    LlmMasterCommands.parseQq("[CQ:at,qq=123456]") shouldBe Some(123456L)
    LlmMasterCommands.parseQq("[CQ:at,qq=123456,name=真葱]") shouldBe Some(123456L)
    LlmMasterCommands.parseQq("[CQ:at,name=真葱,qq=123456]") shouldBe Some(123456L)
    LlmMasterCommands.parseQq("not-a-qq") shouldBe None
  }

  "LlmMasterCommands.parseImpressionEdit" should "only route name/stance on explicit prefixes" in {
    LlmMasterCommands.parseImpressionEdit("称呼：真葱") shouldBe Some(ImpressionEdit.SetName("真葱"))
    LlmMasterCommands.parseImpressionEdit("称呼: 葱葱") shouldBe Some(ImpressionEdit.SetName("葱葱"))
    LlmMasterCommands.parseImpressionEdit("口吻：常互损的老熟人") shouldBe
      Some(ImpressionEdit.SetStance("常互损的老熟人"))
    LlmMasterCommands.parseImpressionEdit("相处: 说话不用端着") shouldBe
      Some(ImpressionEdit.SetStance("说话不用端着"))
    LlmMasterCommands.parseImpressionEdit("删外号：神父") shouldBe
      Some(ImpressionEdit.RemoveAlias("神父"))

    // 普通印象不应被「叫」「说话」误路由
    LlmMasterCommands.parseImpressionEdit("叫他别熬夜") shouldBe Some(ImpressionEdit.AddFact("叫他别熬夜"))
    LlmMasterCommands.parseImpressionEdit("说话很快，爱玩梗") shouldBe
      Some(ImpressionEdit.AddFact("说话很快，爱玩梗"))
    LlmMasterCommands.parseImpressionEdit("   ") shouldBe None
  }

  "LlmMasterCommands.commands" should "register preference management commands" in {
    val names = LlmMasterCommands.commands.map(_.getClass.getSimpleName)
    names.exists(_.contains("ShowPreferences")) shouldBe true
    names.exists(_.contains("AddPreference")) shouldBe true
    names.exists(_.contains("ForgetPreference")) shouldBe true
    names.exists(_.contains("ClearPreferences")) shouldBe true
  }

  it should "keep social/jargon/expression commands and drop person-note commands" in {
    val names = LlmMasterCommands.commands.flatMap(_.names).map(_.toLowerCase).toSet
    names should contain("记黑话")
    names should contain("记说法")
    names should contain("看人")
    names should contain("改印象")
    names should contain noneOf ("记笔记", "看笔记", "删笔记")
  }
}
