package o.lartifa.jam.sourcecheck

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * 用当年的坏写法证明扫描会响，并用当前仓库证明这些写法没有再长出来。
 */
@RunWith(classOf[JUnitRunner])
class LessonScanSpec extends AnyFlatSpec with Matchers {

  private def rules(path: String, source: String): List[String] =
    LessonScan.findingsIn(path, source).map(_.rule)

  "字符串插值" should "抓住 $when 后面紧跟汉字，并放过花括号写法" in {
    val bad = "val user = s\"$when下面是最近的聊天\"\n"
    val found = LessonScan.findingsIn("jam_self/src/main/scala/ChatPromptBuilder.scala", bad)
    found.map(_.rule) shouldBe List("interp-cjk")
    found.head.detail should include ("${when}下面是")

    val good =
      """// s"$when下面是"
        |val note = "不是插值 $when下面是"
        |val user = s"${when}下面是最近的聊天（每行都是「谁：说了什么」）："
        |val escaped = s"$$when下面是"
        |val punct = s"聊天类型：$chatType，会话 ID：$chatId"
        |""".stripMargin
    rules("jam_self/src/main/scala/ChatPromptBuilder.scala", good) shouldBe Nil

    rules("jam_self/src/main/scala/A.scala", "val a = raw\"$x下\"\nval b = s\"\"\"$when下面是\"\"\"\n") shouldBe List(
      "interp-cjk",
      "interp-cjk",
    )
  }

  "HyLogger" should "抓住当年的 ConsoleColoredEnv，并放过注释里的提醒" in {
    val old =
      "loggerInstanceManager.addEnvironment(new ConsoleColoredEnv(config.getColorSupportLevel()));\n"
    val found = LessonScan.findingsIn("picq/PicqBotX.java", old)
    found.map(_.rule) shouldBe List("hylogger-console")
    found.head.detail should include ("ConsoleEnv")

    val comment =
      """/**
        | * 用 ConsoleEnv 而非 ConsoleColoredEnv：后者依赖旧 jansi 原生库，在 Apple Silicon 上会 UnsatisfiedLinkError。
        | */
        |manager.addEnvironment(new ConsoleEnv())
        |""".stripMargin
    rules("jam_self/src/main/scala/o/lartifa/jam/cool/qq/CoolQQLoader.scala", comment) shouldBe Nil
  }

  "3.0-migration 语法" should "拦住 jam_self 的 given 和 enum，并放过 one_bot_runtime" in {
    val givenSrc = "package p\ngiven Conversion[String, Int] = _.length\n"
    rules("jam_self/src/main/scala/A.scala", givenSrc) shouldBe List("migration-given")
    rules("one_bot_runtime/src/main/scala/A.scala", givenSrc) shouldBe Nil
    rules("jam_self/src/main/scala/A.scala", "// given Conversion[String, Int]\n") shouldBe Nil

    val enumSrc = "package p\nenum Color:\n  case Red\n"
    rules("jam_self/src/main/scala/A.scala", enumSrc) shouldBe List("migration-enum")
    rules("plugins/cool_apis/src/main/scala/A.scala", "object C {\n  enum MusicSource {\n    case A\n  }\n}\n") shouldBe List(
      "migration-enum",
    )
    rules("one_bot_runtime/src/main/scala/o/lartifa/jam/onebot/cq/Cq.scala", "object C {\n  enum MusicSource {\n    case A\n  }\n}\n") shouldBe Nil
  }

  "Slick tupled" should "抓住 Row.tupled，并放过 apply.tupled" in {
    val bad = "def * = (id, name) <> (VariablesRow.tupled, VariablesRow.unapply)\n"
    rules("jam_self/src/main/scala/database/schema/VariablesTable.scala", bad) shouldBe List("slick-tupled")
    val good = "def * = (id, name) <> (VariablesRow.apply.tupled, VariablesRow.unapply)\n"
    rules("jam_self/src/main/scala/database/schema/VariablesTable.scala", good) shouldBe Nil
  }

  "Blocks SQL 星号导入" should "抓住被盖住的 zio.Task、靠后的 import zio，以及同文件的 Schema.derived" in {
    val shadowed =
      """import zio.*
        |import zio.blocks.sql.*
        |val t: zio.Task[Int] = ???
        |""".stripMargin
    rules("jam_self/src/main/scala/pool/DBVarPool.scala", shadowed) shouldBe List("blocks-sql-shadow")

    val lateImport =
      """import zio.blocks.sql.*
        |import zio.Task
        |""".stripMargin
    rules("jam_self/src/main/scala/pool/DBVarPool.scala", lateImport) shouldBe List("blocks-sql-shadow")

    val derived =
      """import zio.blocks.sql.*
        |object Row {
        |  implicit val schema: Schema[Row] = Schema.derived
        |}
        |""".stripMargin
    rules("jam_self/src/main/scala/pool/Row.scala", derived) shouldBe List("blocks-sql-schema")

    val ok =
      """import _root_.zio.{Task, ZIO}
        |// https://zioblocks.com/guides/sql-from-zio.md
        |import zio.blocks.sql.*
        |import scala.collection.mutable.ListBuffer
        |val t: Task[Int] = ???
        |""".stripMargin
    rules("jam_self/src/main/scala/plugins/JamPluginLoader.scala", ok) shouldBe Nil

    rules(
      "jam_self/src/main/scala/database/MessageRecord.scala",
      "object MessageRecord {\n  implicit val schema: Schema[MessageRecord] = Schema.derived\n}\n",
    ) shouldBe Nil
  }

  "variables 表" should "抓住 sql 里被引号包住的 type，以及缺 NON_KEYWORDS 的 H2 地址" in {
    val quoted = "sql\"\"\"SELECT \"type\" FROM variables\"\"\"\n"
    rules("jam_self/src/main/scala/pool/DBVarPool.scala", quoted) shouldBe List("h2-quoted-ident")
    val plain = "sql\"\"\"INSERT INTO variables (value, type) VALUES ($value, $textType)\"\"\"\n"
    rules("jam_self/src/main/scala/pool/DBVarPool.scala", plain) shouldBe Nil

    val urlOnly = "cfg.setJdbcUrl(\"jdbc:h2:mem:x;MODE=PostgreSQL\")\n"
    rules("jam_self/src/test/scala/A.scala", urlOnly) shouldBe Nil

    val missing =
      """cfg.setJdbcUrl("jdbc:h2:mem:x;MODE=PostgreSQL")
        |stmt.execute("CREATE TABLE variables (type VARCHAR)")
        |""".stripMargin
    rules("jam_self/src/test/scala/DBVarPoolSpec.scala", missing) shouldBe List("h2-non-keywords")

    val present = missing.replace("MODE=PostgreSQL", "MODE=PostgreSQL;NON_KEYWORDS=VALUE,TYPE")
    rules("jam_self/src/test/scala/DBVarPoolSpec.scala", present) shouldBe Nil
  }

  "ChatInfo 伴生对象" should "抓住 Option 方法里的裸 None，并放过 ChatInfo.None" in {
    val bad =
      """object ChatInfo {
        |  def parseKey(raw: String): Option[ChatInfo] = None
        |}
        |""".stripMargin
    val found = LessonScan.findingsIn("jam_self/src/main/scala/o/lartifa/jam/model/ChatInfo.scala", bad)
    found.map(_.rule) shouldBe List("chatinfo-none")
    found.head.detail should include ("Option.empty")

    val good =
      """object ChatInfo {
        |  def apply(eventMessage: Any): ChatInfo =
        |    eventMessage match {
        |      case null => None
        |    }
        |  def parseKey(raw: String): Option[ChatInfo] =
        |    if (raw.isEmpty) Option.empty else Some(ChatInfo.None)
        |  object None extends ChatInfo("none", -1L)
        |}
        |""".stripMargin
    rules("jam_self/src/main/scala/o/lartifa/jam/model/ChatInfo.scala", good) shouldBe Nil
  }

  "Transactor" should "抓住 fromUrl" in {
    rules("jam_self/src/test/scala/A.scala", "val xa = TransactorZIO.fromUrl(\"jdbc:h2:mem:x\")\n") shouldBe List(
      "transactor-from-url",
    )
    rules("jam_self/src/test/scala/A.scala", "val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)\n") shouldBe Nil
    rules("jam_self/src/main/scala/A.scala", "Right((UrlInput.fromUrl(source.pathAsString), cache))\n") shouldBe Nil
  }

  "构建文件" should "保住 experimental、migration 和 Def.uncached" in {
    val good =
      """ThisBuild / scalacOptions ++= Seq("-source:3.0-migration")
        |lazy val installDist = taskKey[File]("x")
        |lazy val one_bot_runtime = (project in file("one_bot_runtime"))
        |  .settings(
        |    scalacOptions --= Seq("-source:3.0-migration"),
        |    scalacOptions += "-experimental",
        |  )
        |lazy val jam_self = (project in file("jam_self"))
        |  .settings(
        |    scalacOptions += "-experimental",
        |    installDist := Def.uncached { file("x") },
        |  )
        |def jamPlugin(id: String): Project =
        |  Project(id, file(id)).settings(
        |    scalacOptions += "-experimental",
        |  )
        |lazy val cool_apis = jamPlugin("cool_apis")
        |""".stripMargin
    rules("build.sbt", good) shouldBe Nil

    val dropped =
      """ThisBuild / scalacOptions ++= Seq("-deprecation")
        |lazy val one_bot_runtime = (project in file("one_bot_runtime"))
        |  .settings(name := "one_bot_runtime")
        |lazy val jam_self = (project in file("jam_self"))
        |  .settings(installDist := { file("x") })
        |def jamPlugin(id: String): Project = Project(id, file(id))
        |lazy val cool_apis = jamPlugin("cool_apis")
        |""".stripMargin
    val badRules = rules("build.sbt", dropped).distinct
    badRules should contain ("scala3-flags")
    badRules should contain ("sbt-uncached")

    rules(
      "project/FlywayTasks.scala",
      "flywayMigrate := Def.uncached {}\nflywayClean := Def.uncached {}\n",
    ) shouldBe Nil
    rules("project/FlywayTasks.scala", "flywayMigrate := {}\nflywayClean := Def.uncached {}\n") shouldBe List(
      "sbt-uncached",
    )
  }

  "看图压图" should "先找 Homebrew 的 cjpeg，再落到 PATH" in {
    val good =
      """List(
        |  "/opt/homebrew/opt/mozjpeg/bin/cjpeg",
        |  "/usr/local/opt/mozjpeg/bin/cjpeg",
        |  "cjpeg",
        |)
        |""".stripMargin
    rules("jam_self/src/main/scala/o/lartifa/jam/llm/VisionMozJpeg.scala", good) shouldBe Nil
    rules("jam_self/src/main/scala/o/lartifa/jam/llm/VisionMozJpeg.scala", "List(\"cjpeg\")\n") shouldBe List(
      "mozjpeg-path",
    )
  }

  "仓库" should "没有这些旧写法" in {
    val found = LessonScan.scanRepo()
    if (found.nonEmpty) fail(LessonScan.render(found))
  }
}
