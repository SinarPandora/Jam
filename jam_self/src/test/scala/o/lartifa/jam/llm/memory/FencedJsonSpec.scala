package o.lartifa.jam.llm.memory

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class FencedJsonSpec extends AnyFlatSpec with Matchers {

  "stripFence" should "leave plain json unchanged" in {
    FencedJson.stripFence("  {\"a\":1} ") shouldBe """{"a":1}"""
  }

  it should "drop a markdown fence" in {
    val raw = "```json\n{\"a\":1}\n```"
    FencedJson.stripFence(raw) shouldBe """{"a":1}"""
  }

  it should "turn null into an empty string" in {
    FencedJson.stripFence(null) shouldBe ""
  }

  "extractObject" should "keep the outermost braces" in {
    FencedJson.extractObject("说明 {\"a\":1} 结束") shouldBe Some("""{"a":1}""")
  }

  it should "return none when there is no object" in {
    FencedJson.extractObject("[1,2]") shouldBe None
  }
}
