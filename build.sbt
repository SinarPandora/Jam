import sbt.*
import sbt.Keys.*

ThisBuild / organization := "lartifa.o"
ThisBuild / version := "4.2.0"
ThisBuild / scalaVersion := "3.9.0"
ThisBuild / javacOptions ++= Seq("--release", "25")
// 3.0-migration：保留 2.13 写法可编译，并把差异报成警告（json4s Manifest、package object）
// 警告不升成错误。全仓 -deprecation 61 条，-Wunused:all 88 条。-feature / -unchecked 为 0。
// 不开 -Wnonunit-statement：仅 jam_self 一带就有 1345 条，而且会把 ScalaTest 的 shouldBe 当成丢掉的返回值。
ThisBuild / scalacOptions ++= Seq(
  "-source:3.0-migration",
  "-deprecation",
  "-feature",
  "-unchecked",
  "-Wunused:all",
)
ThisBuild / resolvers += "jitpack" at "https://jitpack.io"
// 打包不带 javadoc / scaladoc
ThisBuild / Compile / packageDoc / publishArtifact := false
Global / excludeLintKeys += packageDoc / publishArtifact

val groovyVersion = "3.0.25"
val hikariVersion = "5.1.0"
val scalatestVersion = "3.2.19"
val flywayVersion = "11.7.2"
// 跟 zio-http 3.12 实际带进来的是同一版。写成 2.1.21 时编译用的是 2.1.27，未使用依赖检查会对不上这个 jar
val zioVersion = "2.1.27"
val zioHttpVersion = "3.12.0"
val zioBlocksVersion = "0.0.56"
val zioLoggingVersion = "2.5.5"

lazy val installDist = taskKey[File]("Install app like Gradle installDist")

lazy val commonTestSettings: Seq[Setting[?]] = Seq(
  libraryDependencies ++= Seq(
    "org.scalatest" %% "scalatest" % scalatestVersion % Test,
    "org.scalatestplus" %% "junit-4-13" % s"$scalatestVersion.0" % Test,
    "junit" % "junit" % "4.13.2" % Test,
    "com.github.sbt" % "junit-interface" % "0.13.3" % Test,
  ),
  testOptions += Tests.Argument(TestFrameworks.JUnit, "-q", "-v"),
  // sbt 2 里 test 是 InputTask，挂在 executeTests 上，sbtn test 会先跑未使用依赖检查
  Test / executeTests := (Test / executeTests).dependsOn(unusedCompileDependenciesTest).value,
)

lazy val jam_utils = (project in file("jam_utils"))
  .settings(commonTestSettings*)
  .settings(
    name := "jam_utils",
    libraryDependencies ++= Seq(
      "com.github.pathikrit" %% "better-files" % "3.9.2",
    ),
  )

lazy val one_bot_runtime = (project in file("one_bot_runtime"))
  .settings(commonTestSettings*)
  .settings(
    name := "one_bot_runtime",
    // Blocks next + modern Scala 3 syntax (ThisBuild still uses 3.0-migration for jam_self)
    scalacOptions --= Seq("-source:3.0-migration"),
    scalacOptions += "-experimental",
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio" % zioVersion,
      "dev.zio" %% "zio-http" % zioHttpVersion,
      "dev.zio" %% "zio-blocks-next-schema" % zioBlocksVersion,
      // SLF4J 后端在 zio-logging-slf4j2 里；zio-logging 由它传递带入
      "dev.zio" %% "zio-logging-slf4j2" % zioLoggingVersion,
      // 运行时日志实现，源码不引用
      "ch.qos.logback" % "logback-classic" % "1.5.18" % Runtime,
      "dev.zio" %% "zio-test" % zioVersion % Test,
      "dev.zio" %% "zio-test-sbt" % zioVersion % Test,
    ),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
  )

lazy val jam_self = (project in file("jam_self"))
  .dependsOn(jam_utils, one_bot_runtime)
  .enablePlugins(JavaAppPackaging)
  .settings(commonTestSettings*)
  .settings(FlywayTasks.settings(flywayVersion)*)
  .settings(
    name := "jam_self",
    // one_bot_runtime / zio-blocks-next is @experimental
    scalacOptions += "-experimental",
    Compile / mainClass := Some("o.lartifa.jam.Bootloader"),
    Compile / discoveredMainClasses := Seq("o.lartifa.jam.Bootloader"),
    executableScriptName := "jam_self",
    Test / sources := (Test / sources).value.filterNot(_.getName == "Playground.scala"),
    // Memory / DbSettings / BlocksSql 读 botConfigFile；无 config.file 会 Missing databases
    Test / fork := true,
    Test / javaOptions ++= Seq(
      s"-Dconfig.file=${(baseDirectory.value / "conf" / "bot.conf").getAbsolutePath}",
      // 单测不碰 jam_self/db/memory 文件库，避免与残留进程抢锁把 JamContext 初始化弄挂
      "-Ddatabases.H2.db.url=jdbc:h2:mem:jam-self-test;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    ),
    libraryDependencies ++= Seq(
      "org.reflections" % "reflections" % "0.10.2",
      "net.redhogs.cronparser" % "cron-parser-core" % "3.5",
      "com.zaxxer" % "HikariCP" % hikariVersion,
      // 原先经 slick 传递；bot.conf / DbSettings / LLM 配置都直接 import
      "com.typesafe" % "config" % "1.4.3",
      "org.scala-lang.modules" %% "scala-parallel-collections" % "1.2.0",
      "org.eclipse.jgit" % "org.eclipse.jgit" % "5.13.0.202109080827-r",
      "dev.zio" %% "zio-blocks-next-sql" % zioBlocksVersion,
      "dev.zio" %% "zio-blocks-next-sql-zio" % zioBlocksVersion,
      "org.flywaydb" % "flyway-core" % flywayVersion,
      // 聚合 POM，类在传递的 groovy 模块里。Lambda 脚本和 ScriptRunner 都靠它把整套模块带进来
      "org.codehaus.groovy" % "groovy-all" % groovyVersion,
      "com.lihaoyi" %% "requests" % "0.9.0",
      "org.json4s" %% "json4s-jackson" % "4.0.7",
      // filters 只在 runtime 依赖 core，编译期必须自己声明，版本跟 filters 对齐
      "com.sksamuel.scrimage" % "scrimage-core" % "4.0.31",
      "com.sksamuel.scrimage" % "scrimage-filters" % "4.0.31",
      "com.github.kokorin.jaffree" % "jaffree" % "0.11.0",
      "com.github.houbb" % "pinyin" % "0.4.0",
      // 原先经 HyLogger→HyCommonUtils 传递；业务仍直接用 StopWatch/CronPattern 等
      "cn.hutool" % "hutool-all" % "5.8.48",
      // 编译期没有 import。驱动按 bot.conf 里的类名加载；Flyway 的 PostgreSQL 方言靠 ServiceLoader；
      // jsoup / json-path / httpclient5 被 conf/lambda 脚本 import。Test 会继承 Runtime，打包也会带上。
      "com.h2database" % "h2" % "2.1.212" % Runtime,
      "org.postgresql" % "postgresql" % "42.3.7" % Runtime,
      "org.flywaydb" % "flyway-database-postgresql" % flywayVersion % Runtime,
      "org.jsoup" % "jsoup" % "1.15.3" % Runtime,
      "com.jayway.jsonpath" % "json-path" % "2.7.0" % Runtime,
      "org.apache.httpcomponents.client5" % "httpclient5" % "5.1.3" % Runtime,
    ),
    // 聚合 POM 自己没有类，检查会误报。不能删，见上面的依赖说明。
    unusedCompileDependenciesFilter -= moduleFilter("org.codehaus.groovy", "groovy-all"),
    Universal / javaOptions ++= Seq(
      "-J-Xmx1024m",
      "-J-Xms512m",
      "-J-ea",
      "-J-server",
      "-Dfile.encoding=UTF-8",
    ),
    bashScriptExtraDefines += """app_classpath="$app_classpath:$app_home/plugins/*"""",
    batScriptExtraDefines += """set "APP_CLASSPATH=%APP_CLASSPATH%;%APP_HOME%\plugins\*"""",
    Universal / mappings ++= {
      val converter = fileConverter.value
      val confBase = baseDirectory.value / "conf"
      if (!confBase.exists) Seq.empty
      else {
        val files = (confBase ** "*").get().filter(_.isFile)
        files
          .filterNot { f =>
            val n = f.getName
            n.contains("test") || n.contains("local")
          }
          .map { f =>
            val rel = confBase.toURI.relativize(f.toURI).getPath
            converter.toVirtualFile(f.toPath) -> s"conf/$rel"
          }
      }
    },
    // Unrolled: `.value` cannot sit inside a dynamic map over project ids
    Universal / mappings ++= {
      val jars = Seq(
        (LocalProject("cool_apis") / Compile / packageBin).value,
      )
      jars.map(j => j -> s"plugins/${j.name}")
    },
    installDist := Def.uncached {
      val staged = (Universal / stage).value
      // 固定在模块 target/install，避免 sbt 2 的 target/out/... 布局改掉 verify-jam 路径
      val dest = baseDirectory.value / "target" / "install" / name.value
      IO.delete(dest)
      IO.copyDirectory(staged, dest, overwrite = true, preserveLastModified = true)
      streams.value.log.info(s"Installed distribution to $dest")
      dest
    },
  )

def jamPlugin(id: String): Project =
  Project(id, file(s"plugins/$id"))
    .dependsOn(jam_self)
    .settings(commonTestSettings*)
    .settings(
      name := id,
      version := "0.1",
      // jam_self / zio-blocks-next is @experimental
      scalacOptions += "-experimental",
      Test / sources := (Test / sources).value.filterNot(_.getName == "Playground.scala"),
    )

lazy val cool_apis = jamPlugin("cool_apis")

lazy val root = (project in file("."))
  .aggregate(
    jam_utils,
    one_bot_runtime,
    jam_self,
    cool_apis,
  )
  .settings(
    name := "Jam",
    publish / skip := true,
  )
