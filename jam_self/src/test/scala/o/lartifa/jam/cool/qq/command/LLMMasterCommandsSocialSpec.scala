package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.LLMMasterCommands.ImpressionEdit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LLMMasterCommandsSocialSpec extends AnyFlatSpec with Matchers {

  "LLMMasterCommands.parseQQ" should "accept raw qq and CQ:at with or without extra params" in {
    LLMMasterCommands.parseQQ("123456") shouldBe Some(123456L)
    LLMMasterCommands.parseQQ("[CQ:at,qq=123456]") shouldBe Some(123456L)
    LLMMasterCommands.parseQQ("[CQ:at,qq=123456,name=真葱]") shouldBe Some(123456L)
    LLMMasterCommands.parseQQ("[CQ:at,name=真葱,qq=123456]") shouldBe Some(123456L)
    LLMMasterCommands.parseQQ("not-a-qq") shouldBe None
  }

  "LLMMasterCommands.parseImpressionEdit" should "only route name/stance on explicit prefixes" in {
    LLMMasterCommands.parseImpressionEdit("称呼：真葱") shouldBe Some(ImpressionEdit.SetName("真葱"))
    LLMMasterCommands.parseImpressionEdit("称呼: 葱葱") shouldBe Some(ImpressionEdit.SetName("葱葱"))
    LLMMasterCommands.parseImpressionEdit("口吻：常互损的老熟人") shouldBe
      Some(ImpressionEdit.SetStance("常互损的老熟人"))
    LLMMasterCommands.parseImpressionEdit("相处: 说话不用端着") shouldBe
      Some(ImpressionEdit.SetStance("说话不用端着"))
    LLMMasterCommands.parseImpressionEdit("删外号：神父") shouldBe
      Some(ImpressionEdit.RemoveAlias("神父"))

    // 普通印象不应被「叫」「说话」误路由
    LLMMasterCommands.parseImpressionEdit("叫他别熬夜") shouldBe Some(ImpressionEdit.AddFact("叫他别熬夜"))
    LLMMasterCommands.parseImpressionEdit("说话很快，爱玩梗") shouldBe
      Some(ImpressionEdit.AddFact("说话很快，爱玩梗"))
    LLMMasterCommands.parseImpressionEdit("   ") shouldBe None
  }

  "LLMMasterCommands.commands" should "register preference management commands" in {
    val names = LLMMasterCommands.commands.map(_.getClass.getSimpleName)
    names.exists(_.contains("ShowPreferences")) shouldBe true
    names.exists(_.contains("AddPreference")) shouldBe true
    names.exists(_.contains("ForgetPreference")) shouldBe true
    names.exists(_.contains("ClearPreferences")) shouldBe true
  }

  it should "keep social/jargon/expression commands and drop person-note commands" in {
    val names = LLMMasterCommands.commands.flatMap(_.names).map(_.toLowerCase).toSet
    names should contain("记黑话")
    names should contain("记说法")
    names should contain("看人")
    names should contain("改印象")
    names should contain noneOf ("记笔记", "看笔记", "删笔记")
  }
}
