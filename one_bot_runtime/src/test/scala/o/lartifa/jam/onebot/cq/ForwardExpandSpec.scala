package o.lartifa.jam.onebot.cq

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ForwardExpandSpec extends AnyFlatSpec with Matchers {

  "ForwardExpand.extractIds" should "read id from CQ forward" in {
    ForwardExpand.extractIds("[CQ:forward,id=abc123]") shouldBe List("abc123")
    ForwardExpand.extractIds("看这个[CQ:forward,id=x1]和[CQ:forward,id=x2]") shouldBe List("x1", "x2")
  }

  it should "ignore non-forward" in {
    ForwardExpand.extractIds("普通消息 [CQ:image,file=a]") shouldBe Nil
  }

  "ForwardExpand.formatNodes" should "render nickname and text" in {
    val text = ForwardExpand.formatNodes(
      List(
        ForwardExpand.Node(1L, "喵君", "你好"),
        ForwardExpand.Node(2L, "", "世界"),
      ),
    )
    text should include("[合并转发]")
    text should include("喵君(1)：你好")
    text should include("2：世界")
  }

  "ForwardExpand.expand" should "replace CQ with resolved body" in {
    val out = ForwardExpand.expand(
      "前[CQ:forward,id=f1]后",
      id => if (id == "f1") Some("[合并转发]\n甲：内容") else None,
    )
    out shouldBe "前[合并转发]\n甲：内容后"
  }

  it should "keep CQ when resolve fails" in {
    ForwardExpand.expand("[CQ:forward,id=missing]", _ => None) shouldBe "[CQ:forward,id=missing]"
  }
}
