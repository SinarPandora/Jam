package o.lartifa.jam.common.util

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * 拦住静默吞错。`sbtn test` 会扫 main 源码；样例用来证明旧写法会被点名要求改成 orLogDefault。
 */
@RunWith(classOf[JUnitRunner])
class SilentSwallowScanSpec extends AnyFlatSpec with Matchers {

  "静默吞错扫描" should "抓住 catchAll 丢掉错误的旧写法，并点名 orLogDefault" in {
    val src = "effect.catchAll(_ => ZIO.succeed(Nil))\n"
    val found = SilentSwallowScan.findingsIn("Sample.scala", src)
    found should not be empty
    found.head.message should include("orLogDefault")
    SilentSwallowScan.render(found) should include("orLogDefault")
  }

  it should "抓住跨行的 catchAll { _ => } 和 recover { case _ => }" in {
    val src =
      """effect
        |  .catchAll { _ =>
        |    ZIO.succeed(0)
        |  }
        |  .recover { case _ =>
        |    default
        |  }
        |""".stripMargin
    val found = SilentSwallowScan.findingsIn("Sample.scala", src)
    found.map(_.method) shouldBe List("catchAll", "recover")
    found.foreach(_.message should include("orLogDefault"))
  }

  it should "抓住绑定了名字但完全没用到的写法" in {
    val src = "effect.catchAll(err => ZIO.succeed(0))\n"
    SilentSwallowScan.findingsIn("Sample.scala", src) should not be empty
  }

  it should "放过已经把错误记下来的 catchAll 和 catchAllCause" in {
    val src =
      """effect.catchAll { err =>
        |  ZIO.succeed(logDebug(s"记忆旁听失败：${err.getMessage}"))
        |}
        |effect.catchAllCause { cause =>
        |  ZIO.succeed(logWarning(s"LLM 闲聊受理失败：${cause.prettyPrint.take(800)}"))
        |}
        |tried.recover { case err =>
        |  logger.error("昨日天气解析失败", err)
        |}
        |""".stripMargin
    SilentSwallowScan.findingsIn("Sample.scala", src) shouldBe Nil
  }

  it should "放过注释和字符串里的旧写法" in {
    val src =
      """// effect.catchAll(_ => ZIO.succeed(Nil))
        |val note = "catchAll(_ => ZIO.succeed(Nil))"
        |effect.catchAll { err =>
        |  ZIO.succeed(err.getMessage)
        |}
        |""".stripMargin
    SilentSwallowScan.findingsIn("Sample.scala", src) shouldBe Nil
  }

  it should "确认 main 源码里没有静默吞错" in {
    val found = SilentSwallowScan.scanMainSources()
    if (found.nonEmpty) fail(SilentSwallowScan.render(found))
  }
}
