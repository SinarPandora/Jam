package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyJudgeSpec extends AnyFlatSpec with Matchers {

  "ReplyJudge.parse" should "read 回 and 接 as yes" in {
    ReplyJudge.parse("回") shouldBe Some(true)
    ReplyJudge.parse("接") shouldBe Some(true)
    ReplyJudge.parse("  回吧") shouldBe Some(true)
  }

  it should "prefer 不" in {
    ReplyJudge.parse("不回") shouldBe Some(false)
    ReplyJudge.parse("不接") shouldBe Some(false)
  }

  it should "reject blank or chatter" in {
    ReplyJudge.parse("") shouldBe None
    ReplyJudge.parse("嗯好的") shouldBe None
    ReplyJudge.parse(null) shouldBe None
  }

  "ReplyJudge.buildUser" should "mark lull scenes" in {
    val text = ReplyJudge.buildUser(Seq("你：在吗"), "吃了吗", lull = true)
    text should include("静了一会儿")
    text should include("吃了吗")
  }
}
