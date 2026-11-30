package o.lartifa.jam.llm

import o.lartifa.jam.model.commands.*
import o.lartifa.jam.plugins.lambda.RunLambda
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SsdlRewriteClassifySpec extends AnyFlatSpec with Matchers {

  "SsdlRewriteClassify.isHardSendType" should "treat text reply as soft" in {
    SsdlRewriteClassify.isHardSendType(SendMessage.SEND_TEXT) shouldBe false
  }

  it should "treat pic / audio as hard" in {
    SsdlRewriteClassify.isHardSendType(SendMessage.SEND_PIC) shouldBe true
    SsdlRewriteClassify.isHardSendType(SendMessage.SEND_AUDIO) shouldBe true
  }

  "SsdlRewriteClassify.isHardLeaf" should "treat ask / lambda / WhatICanDo as hard" in {
    SsdlRewriteClassify.isHardLeaf(
      Ask(RenderStrTemplate("问", Seq()), Ask.CurrentSender, Map.empty, None),
    ) shouldBe true
    SsdlRewriteClassify.isHardLeaf(RunLambda("x.groovy", Seq())) shouldBe true
    SsdlRewriteClassify.isHardLeaf(WhatICanDo) shouldBe true
  }
}
