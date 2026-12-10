package o.lartifa.jam.testing

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/** 证明私拷会再次被扫出来，并且当前测试树里已经没有这些拷贝。 */
@RunWith(classOf[JUnitRunner])
class TestHelperCopyScanSpec extends AnyFlatSpec with Matchers {

  "TestHelperCopyScan" should "flag a reintroduced private copy" in {
    val sample =
      "class Copy {\n" +
        "  private def " + "awaitUntil(cond: => Boolean): Unit = ()\n" +
        "  private def " + "runZio[A](task: Int): A = ???\n" +
        "  private def " + "makeGroupMsg(): Unit = ()\n" +
        "    Runtime.default" + ".unsafe.run(task).getOrThrowFiberFailure()\n" +
        "    Runtime.default" + ".unsafe\n        " + ".run(task)\n" +
        "}\n"
    val hits = TestHelperCopyScan.offendersIn("CopySpec.scala", sample)
    hits.map(_.kind).toSet shouldBe Set("awaitUntil", "runZio", "makeGroupMsg", "unsafe-run")
  }

  it should "ignore the shared TestSupport file" in {
    val sample = "object TestSupport {\n  def " + "awaitUntil(): Unit = ()\n}\n"
    TestHelperCopyScan.offendersIn("TestSupport.scala", sample) shouldBe Nil
  }

  it should "find no private copies under test sources" in {
    val hits = TestHelperCopyScan.offendersUnder()
    withClue(hits.mkString("\n") + "\n") {
      hits shouldBe empty
    }
  }
}
