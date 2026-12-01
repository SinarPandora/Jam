package o.lartifa.jam.onebot.cq

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyExpandSpec extends AnyFlatSpec with Matchers {

  "ReplyExpand.extractIds" should "read id from CQ reply" in {
    ReplyExpand.extractIds("[CQ:reply,id=1158230489]") shouldBe List(1158230489L)
    ReplyExpand.extractIds("前[CQ:reply,id=1]中[CQ:reply,id=2]后") shouldBe List(1L, 2L)
  }

  it should "ignore non-reply" in {
    ReplyExpand.extractIds("普通消息 [CQ:image,file=a]") shouldBe Nil
    ReplyExpand.extractIds("[CQ:reply,id=not-a-number]") shouldBe Nil
  }

  "ReplyExpand.formatQuote" should "render who and body" in {
    ReplyExpand.formatQuote("花匠", "做了一个梦") shouldBe "[引用]花匠：做了一个梦"
    ReplyExpand.formatQuote("", "") shouldBe "[引用]有人：（空）"
  }

  it should "clip a very long quote" in {
    val long = "梦" * 2500
    val out = ReplyExpand.formatQuote("花匠", long)
    out.length should be < 2100
    out should endWith("…")
  }

  "ReplyExpand.expand" should "replace CQ with resolved quote" in {
    val raw = "[CQ:reply,id=9][CQ:at,qq=1] 评价一下"
    val out = ReplyExpand.expand(
      raw,
      id => if (id == 9L) Some(ReplyExpand.formatQuote("花匠", "梦到寿司")) else None,
    )
    out shouldBe "[引用]花匠：梦到寿司[CQ:at,qq=1] 评价一下"
  }

  it should "keep CQ when resolve fails" in {
    ReplyExpand.expand("[CQ:reply,id=404] 评价一下", _ => None) shouldBe
      "[CQ:reply,id=404] 评价一下"
  }
}
