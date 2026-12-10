package o.lartifa.jam.source

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * 拦住 Scala 源文件继续变长。`sbtn test` 会扫仓库；下面的样例用来证明超限时会告诉你下一步怎么做。
 */
@RunWith(classOf[JUnitRunner])
class SourceLineLimitSpec extends AnyFlatSpec with Matchers {

  "行数统计" should "把最后一行没有换行符的文件也算进去" in {
    SourceLineLimit.lineCount("") shouldBe 0
    SourceLineLimit.lineCount("a") shouldBe 1
    SourceLineLimit.lineCount("a\n") shouldBe 1
    SourceLineLimit.lineCount("a\nb") shouldBe 2
    SourceLineLimit.lineCount("a\nb\n") shouldBe 2
  }

  "行数上限" should "拦住超过上限的新文件，并说明要拆开、不要加进基线" in {
    val found = SourceLineLimit.problems(Map("New.scala" -> 501), Map.empty)
    found.map(_.path) shouldBe List("New.scala")
    val message = found.head.message
    message should include("超过 500 行上限")
    message should include("请拆开")
    message should include("不要把它加进基线")
  }

  it should "放过正好等于上限的文件" in {
    SourceLineLimit.problems(Map("Ok.scala" -> 500), Map.empty) shouldBe Nil
  }

  it should "放过和基线一样长的文件" in {
    SourceLineLimit.problems(Map("Same.scala" -> 800), Map("Same.scala" -> 800)) shouldBe Nil
  }

  it should "拦住基线里的文件变长，并说明要拆出去、不能把基线改大" in {
    val found = SourceLineLimit.problems(Map("Grew.scala" -> 801), Map("Grew.scala" -> 800))
    found.map(_.path) shouldBe List("Grew.scala")
    val message = found.head.message
    message should include("现在 801 行")
    message should include("基线是 800 行")
    message should include("拆到别的文件")
    message should include("不能改大")
  }

  it should "在基线文件变短后，要求把基线改成现在的行数" in {
    val found = SourceLineLimit.problems(Map("Shrunk.scala" -> 700), Map("Shrunk.scala" -> 750))
    val message = found.head.message
    message should include("现在 700 行")
    message should include("基线还写着 750 行")
    message should include("请把基线改成 700")
  }

  it should "在文件已经不超过上限时，要求从基线里删掉" in {
    val found = SourceLineLimit.problems(Map("Under.scala" -> 400), Map("Under.scala" -> 900))
    found.head.message should include("请从基线里删掉它")
  }

  it should "在基线里的文件已经不存在时，要求删掉记录" in {
    val found = SourceLineLimit.problems(Map.empty, Map("Gone.scala" -> 900))
    found.head.message should include("仓库里已经没有这个文件")
    found.head.message should include("请删掉这条记录")
  }

  it should "拒绝把还没超限的文件写进基线" in {
    val found = SourceLineLimit.problems(Map("Small.scala" -> 100), Map("Small.scala" -> 100))
    found.head.message should include("并没有超过 500 行上限")
    found.head.message should include("请删掉这条")
  }

  it should "确认仓库里的 Scala 源文件没有超过行数上限" in {
    val found = SourceLineLimit.problems(SourceLineLimit.measure(), SourceLineBaseline.lines)
    if (found.nonEmpty) fail(SourceLineLimit.render(found))
  }
}
