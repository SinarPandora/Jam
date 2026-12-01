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

  "ReplyBubbles.pack" should "pair short sentences and isolate long ones" in {
    ReplyBubbles.pack(List("短一。", "短二。")) shouldBe List("短一。短二。")
    val long = ("长" * (ReplyBubbles.LongSentenceChars + 1)) + "。"
    ReplyBubbles.pack(List(long, "短。")) shouldBe List(long, "短。")
  }

  "ReplyBubbles.bubbles" should "strip then pack" in {
    ReplyBubbles.bubbles("<think>x</think>你好。世界！下一段。") shouldBe List("你好。世界！", "下一段。")
  }
}
