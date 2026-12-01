package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyBubblesSpec extends AnyFlatSpec with Matchers {

  "ReplyBubbles.stripThinking" should "drop think tags and reasoning lines" in {
    ReplyBubbles.stripThinking("<think>先推一遍</think>你好呀") shouldBe "你好呀"
    ReplyBubbles.stripThinking("思考：别说出来\n其实还好") shouldBe "其实还好"
    ReplyBubbles.stripThinking("<think>未闭合") shouldBe ""
  }

  "ReplyBubbles.splitSentences" should "cut on Chinese ends and keep decimals" in {
    ReplyBubbles.splitSentences("你好。世界！") shouldBe List("你好。", "世界！")
    ReplyBubbles.splitSentences("价格是3.14元左右") shouldBe List("价格是3.14元左右")
    ReplyBubbles.splitSentences("没有标点一整段") shouldBe List("没有标点一整段")
  }

  "ReplyBubbles.pack" should "group 2 to 3 short sentences and isolate long ones" in {
    ReplyBubbles.pack(List("短一。", "短二。")) shouldBe List("短一。短二。")
    ReplyBubbles.pack(List("短一。", "短二。", "短三。")) shouldBe List("短一。短二。短三。")
    ReplyBubbles.pack(List("一。", "二。", "三。", "四。")) shouldBe List("一。二。三。", "四。")
    val long = ("长" * (ReplyBubbles.LongSentenceChars + 1)) + "。"
    ReplyBubbles.pack(List(long, "短一。", "短二。")) shouldBe List(long, "短一。短二。")
  }

  "ReplyBubbles.bubbles" should "strip then pack without truncating total chars" in {
    ReplyBubbles.bubbles("<think>x</think>你好。世界！下一段。第四句。") shouldBe List("你好。世界！下一段。", "第四句。")
    val longBody = (1 to 10).map(i => s"第${i}句内容稍微长一点点好方便凑字数。").mkString
    val out = ReplyBubbles.bubbles(longBody)
    out.mkString shouldBe longBody
  }

  "ReplyBubbles.clipAtSentence" should "prefer sentence or clause boundary when exceeding maxChars" in {
    ReplyBubbles.clipAtSentence("第一句已经说完。第二句很长很长要被截掉很多内容", 15) shouldBe "第一句已经说完。"
    ReplyBubbles.clipAtSentence("这是一段很长没有句号的话，但是中间有一个逗号用来断开看看效果", 20) shouldBe "这是一段很长没有句号的话"
    ReplyBubbles.clipAtSentence("短回复", 80) shouldBe "短回复"
  }
}
