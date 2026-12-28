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

  "ReplyExpand.extractAtQQIds" should "collect at targets in order" in {
    ReplyExpand.extractAtQQIds("[CQ:at,qq=11] hi [CQ:at,qq=22,name=葱]") shouldBe List(11L, 22L)
    ReplyExpand.extractAtQQIds("无 at") shouldBe Nil
  }

  "ReplyExpand.containsAtBot / atsOthersNotBot" should "distinguish bot and others" in {
    val msg = "[CQ:at,qq=9][CQ:at,qq=596] 你说"
    ReplyExpand.containsAtBot(msg, 9L) shouldBe true
    ReplyExpand.atsOthersNotBot(msg, 9L) shouldBe true
    ReplyExpand.atsOthersNotBot("[CQ:at,qq=9] 在吗", 9L) shouldBe false
    ReplyExpand.atsOthersNotBot("[CQ:at,qq=596] 你说艾尔菲斯", 9L) shouldBe true
  }

  it should "recognize the bot by whole qq number, with or without name" in {
    ReplyExpand.containsAtBot("[CQ:at,qq=123,name=果酱] 在吗", 123L) shouldBe true
    ReplyExpand.containsAtBot("[CQ:at,name=果酱,qq=123] 在吗", 123L) shouldBe true
    ReplyExpand.containsAtBot("[CQ:at,qq=1234,name=杯子] 在吗", 123L) shouldBe false
    ReplyExpand.containsAtBot("[CQ:at,qq=1234] 在吗", 123L) shouldBe false
    ReplyExpand.containsAtBot("[CQ:at,qq=5123] 在吗", 123L) shouldBe false
    ReplyExpand.containsAtBot("[CQ:at,qq=all] 开会", 123L) shouldBe false
    ReplyExpand.containsAtBot("[CQ:at,qq=0]", 0L) shouldBe false
  }

  "ReplyExpand.expandMentions" should "prefer resolver over CQ name, then qq" in {
    ReplyExpand.expandMentions(
      "[CQ:at,qq=1,name=神父今天填坑了吗] 你好",
      _ => Some("习子"),
    ) shouldBe "@习子 你好"

    ReplyExpand.expandMentions(
      "[CQ:at,qq=1,name=真葱] 你好",
      _ => None,
    ) shouldBe "@真葱 你好"

    ReplyExpand.expandMentions(
      "[CQ:at,qq=2] 你好",
      id => if (id == 2L) Some("大菜狗") else None,
    ) shouldBe "@大菜狗 你好"

    ReplyExpand.expandMentions("[CQ:at,qq=3] 你好", _ => None) shouldBe "@3 你好"
  }

  "ReplyExpand.separateQuoteBody" should "break quote and body onto two lines" in {
    ReplyExpand.separateQuoteBody("[引用]花匠：梦到寿司@真葱 评价一下") shouldBe
      "[引用]花匠：梦到寿司\n@真葱 评价一下"
  }

  it should "keep quoted image CQ on the quote line and split before @" in {
    val img = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    ReplyExpand.separateQuoteBody(s"[引用]对：$img@对 mayaru 的学校厕所.jpg") shouldBe
      s"[引用]对：$img\n@对 mayaru 的学校厕所.jpg"
  }

  it should "split before unexpanded CQ at without cutting image CQ" in {
    val img = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    ReplyExpand.separateQuoteBody(s"[引用]对：$img[CQ:at,qq=1] 看看") shouldBe
      s"[引用]对：$img\n[CQ:at,qq=1] 看看"
  }

  "ReplyExpand.expandForChat" should "expand reply, at, and separate quote" in {
    val out = ReplyExpand.expandForChat(
      "[CQ:reply,id=9][CQ:at,qq=1] 评价一下",
      id => if (id == 9L) Some(ReplyExpand.formatQuote("花匠", "梦到寿司")) else None,
      id => if (id == 1L) Some("真葱") else None,
    )
    out shouldBe "[引用]花匠：梦到寿司\n@真葱 评价一下"
  }

  it should "keep quoted image on quote line through expand + at + separate" in {
    val img = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    val out = ReplyExpand.expandForChat(
      "[CQ:reply,id=9][CQ:at,qq=2104971390] mayaru 的学校厕所.jpg",
      id => if (id == 9L) Some(ReplyExpand.formatQuote("对", img)) else None,
      id => if (id == 2104971390L) Some("对") else None,
    )
    out shouldBe s"[引用]对：$img\n@对 mayaru 的学校厕所.jpg"
  }
}
