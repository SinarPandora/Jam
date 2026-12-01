package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PersonaFactsSyncSpec extends AnyFlatSpec with Matchers {

  "PersonaFactsSync.parseLines" should "keep one fact per line and skip comments/headers" in {
    val raw =
      """# 注释
        |【人设】
        |讨厌披萨，坚决不吃
        |
        |喜欢红茶
        |喜欢酱香饼
        |""".stripMargin
    PersonaFactsSync.parseLines(raw) shouldBe Seq(
      "讨厌披萨，坚决不吃",
      "喜欢红茶",
      "喜欢酱香饼",
    )
  }

  it should "dedupe and clip long lines" in {
    val long = "a" * 500
    PersonaFactsSync.parseLines(s"$long\n喜欢红茶\n喜欢红茶") shouldBe Seq(
      "a" * 400,
      "喜欢红茶",
    )
  }
}
