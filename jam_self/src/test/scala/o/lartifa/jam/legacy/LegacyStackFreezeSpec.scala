package o.lartifa.jam.legacy

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * 冻住 Slick 和 HyLogger。`sbtn test` 会扫源码。
 * 样例证明：用量变多时失败信息会点名该用哪套；用量变少时会要求把基线改小。
 */
@RunWith(classOf[JUnitRunner])
class LegacyStackFreezeSpec extends AnyFlatSpec with Matchers {

  "旧栈冻结" should "不把注释里的 slick. 和 loggerFactory 算进去" in {
    val src =
      """// import slick.jdbc.PostgresProfile
        |/* JamContext.loggerFactory */
        |val ok = 1
        |""".stripMargin
    LegacyStackFreeze.slickLine(src) shouldBe None
    LegacyStackFreeze.hyLoggerLine(src) shouldBe None
  }

  it should "不把 HOCON 的 # 注释算进去" in {
    val src = "# profile = slick.jdbc.H2Profile$\nkey = 1\n"
    LegacyStackFreeze.slickLine(src, hashComments = true) shouldBe None
  }

  it should "把字符串和 import 里的 slick. 算作引用" in {
    LegacyStackFreeze.slickLine("val profile = \"slick.jdbc.PostgresProfile\"\n") shouldBe Some(1)
    val src = "package x\nimport slick.jdbc.PostgresProfile\n"
    LegacyStackFreeze.slickLine(src) shouldBe Some(2)
  }

  it should "同一个文件里多次出现 loggerFactory 只记第一行" in {
    val src =
      """import cc.moecraft.logger.HyLogger
        |JamContext.loggerFactory.get()
        |JamContext.loggerFactory.get()
        |""".stripMargin
    LegacyStackFreeze.hyLoggerLine(src) shouldBe Some(1)
  }

  it should "抓住旧栈区域以外的新 Slick 文件，并写明改用 zio-blocks-sql" in {
    val hits = List(LegacyStackFreeze.FileHit("jam_self/src/main/scala/o/lartifa/jam/database/NewQuery.scala", 3))
    val drift = LegacyStackFreeze.drift(hits, LegacyStackFreeze.slickOutsideBaselineFiles)
    val message = LegacyStackFreeze.explainSlick(drift, baselineCount = 0)
    message should include("从 0 个文件涨到 1 个")
    message should include("zio-blocks-sql")
    message should include("BlocksSql.sharedTransactor")
    message should include("slickOutsideBaseline 只能往小改")
    message should include("slickLegacyArea")
    message should include("NewQuery.scala:3")
  }

  it should "抓住新的 HyLogger 文件，并写明改用 ZIO.log" in {
    val hits = LegacyStackFreeze.hyLoggerBaselineFiles.toList.sorted.map { path =>
      LegacyStackFreeze.FileHit(path, 1)
    } :+ LegacyStackFreeze.FileHit(
      "jam_self/src/main/scala/o/lartifa/jam/common/util/LoggedFallback.scala",
      12,
    )
    val drift = LegacyStackFreeze.drift(hits, LegacyStackFreeze.hyLoggerBaselineFiles)
    val message = LegacyStackFreeze.explainHyLogger(drift)
    val n = LegacyStackFreeze.HyLoggerBaseline
    message should include(s"从 ${n} 个文件涨到 ${n + 1} 个")
    message should include("ZIO.logInfo")
    message should include("ZIO.logWarning")
    message should include("hyLoggerBaseline 只能往小改")
    message should include("LoggedFallback.scala:12")
    message should include("JamContext.loggerFactory")
  }

  it should "在用量下降时要求把基线改小" in {
    val baseline = Set(
      "jam_self/src/main/scala/o/lartifa/jam/database/Memory.scala",
      "jam_self/src/main/scala/o/lartifa/jam/pool/StepPool.scala",
    )
    val hits = List(LegacyStackFreeze.FileHit("jam_self/src/main/scala/o/lartifa/jam/database/Memory.scala", 9))
    val drift = LegacyStackFreeze.drift(hits, baseline)
    val message = LegacyStackFreeze.explainHyLogger(drift, baselineCount = 2)
    message should include("从 2 个文件降到 1 个")
    message should include("hyLoggerBaseline 改成 1")
    message should include("hyLoggerBaselineFiles")
    message should include("免得以后又能涨回去")
    message should include("StepPool.scala")
  }

  it should "文件有增有减时也对不上，即使个数没变" in {
    val baseline = Set("a/Old.scala")
    val hits = List(LegacyStackFreeze.FileHit("b/New.scala", 4))
    val drift = LegacyStackFreeze.drift(hits, baseline)
    val message = LegacyStackFreeze.explainSlick(drift, baselineCount = 1)
    message should include("有增有减")
    message should include("New.scala:4")
    message should include("Old.scala")
    message should include("只能往小改")
  }

  it should "守住 Slick 旧栈区域以外的基线" in {
    val root = LegacyStackFreeze.repoRoot()
    val problems = LegacyStackFreeze.legacyAreaProblems(root)
    if (problems.nonEmpty) fail(problems.mkString("\n"))
    LegacyStackFreeze.slickLegacyArea.size shouldBe 0
    LegacyStackFreeze.slickOutsideBaselineFiles.size shouldBe LegacyStackFreeze.SlickOutsideBaseline
    val hits = LegacyStackFreeze.slickOutside(root)
    val drift = LegacyStackFreeze.drift(hits, LegacyStackFreeze.slickOutsideBaselineFiles)
    if (!drift.unchanged) fail(LegacyStackFreeze.explainSlick(drift))
    hits shouldBe empty
  }

  it should "守住 HyLogger 基线" in {
    LegacyStackFreeze.hyLoggerBaselineFiles.size shouldBe LegacyStackFreeze.HyLoggerBaseline
    val root = LegacyStackFreeze.repoRoot()
    val hits = LegacyStackFreeze.hyLoggerFiles(root)
    val drift = LegacyStackFreeze.drift(hits, LegacyStackFreeze.hyLoggerBaselineFiles)
    if (!drift.unchanged) fail(LegacyStackFreeze.explainHyLogger(drift))
    hits.map(_.path).toSet shouldBe LegacyStackFreeze.hyLoggerBaselineFiles
  }
}
