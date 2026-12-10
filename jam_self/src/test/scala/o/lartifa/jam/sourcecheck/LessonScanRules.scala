package o.lartifa.jam.sourcecheck

import scala.collection.mutable.ListBuffer

/** 各条旧写法规则。 */
private[sourcecheck] object LessonScanRules {
  def migrationModule(path: String): Boolean = {
    val p = path.replace('\\', '/')
    p.endsWith(".scala") &&
      (p.startsWith("jam_self/") || p.startsWith("jam_utils/") || p.startsWith("plugins/"))
  }
  def scanMaskedScala(path: String, source: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    val masked = LessonScanText.maskNonCode(source)
    coloredEnv(path, source, masked, out)
    fromUrl(path, source, masked, out)
    tupled(path, source, masked, out)
    if (migrationModule(path)) {
      givenDefs(path, source, masked, out)
      enumDefs(path, source, masked, out)
    }
    blocksSql(path, source, masked, out)
    chatInfoNone(path, source, masked, out)
  }

  def scanMaskedJava(path: String, source: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    val masked = LessonScanText.maskNonCode(source)
    coloredEnv(path, source, masked, out)
    fromUrl(path, source, masked, out)
  }

  def coloredEnv(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    LessonScanText.Colored.findAllMatchIn(masked).foreach { m =>
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, m.start),
        "hylogger-console",
        "不要用 HyLogger 的 ConsoleColoredEnv。它依赖旧 jansi，在 Apple Silicon 上会 UnsatisfiedLinkError。请用 ConsoleEnv。",
      )
    }
  }

  def fromUrl(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    LessonScanText.FromUrl.findAllMatchIn(masked).foreach { m =>
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, m.start),
        "transactor-from-url",
        "不要用 TransactorZIO.fromUrl。H2 测试里会偶发找不到驱动。请用 HikariDataSource 和 TransactorZIO.fromDataSource。",
      )
    }
  }

  def tupled(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    LessonScanText.Tupled.findAllMatchIn(masked).foreach { m =>
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, m.start),
        "slick-tupled",
        "Slick 生成的 Row.tupled 在 Scala 3 里不存在。改成 Row.apply.tupled。",
      )
    }
  }

  def givenDefs(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    LessonScanText.GivenWord.findAllMatchIn(masked).foreach { m =>
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, m.start),
        "migration-given",
        "这个模块还开着 -source:3.0-migration，given 会编不过。Conversion 用 implicit def，Schema 用 implicit val。",
      )
    }
  }

  def enumDefs(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    LessonScanText.EnumDef.findAllMatchIn(masked).foreach { m =>
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, m.start),
        "migration-enum",
        "这个模块还开着 -source:3.0-migration，enum 是非法定义。改成 sealed trait，case object 放在 object 里。",
      )
    }
  }

  def blocksSql(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    val stars = LessonScanText.SqlStar.findAllMatchIn(masked).toList
    if (stars.isEmpty) return
    if (LessonScanText.SchemaDerived.findFirstMatchIn(masked).nonEmpty)
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, LessonScanText.SchemaDerived.findFirstMatchIn(masked).get.start),
        "blocks-sql-schema",
        "这个文件已经 import 了 zio.blocks.sql.*，不要再写 Schema.derived。把 Record 放到 database 包的单独文件，用 implicit val。",
      )
    val after = stars.map(_.end).max
    LessonScanText.ZioUpper.findAllMatchIn(masked.substring(after)).foreach { m =>
      val at = after + m.start
      if (!LessonScanText.rootPrefixed(masked, at) && !LessonScanText.lineHasImport(masked, at))
        out += LessonScan.Finding(
          path,
          LessonScanText.lineOf(source, at),
          "blocks-sql-shadow",
          "import zio.blocks.sql.* 之后，zio." + m.group(1) + " 会指到 zio.blocks.sql.zio。类型用未限定名，或写成 _root_.zio." + m.group(1) + "。",
        )
    }
    LessonScanText.ImportZio.findAllMatchIn(masked.substring(after)).foreach { m =>
      val at = after + m.start
      out += LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, at),
        "blocks-sql-shadow",
        "import zio.blocks.sql.* 之后不要再 import zio。名字 zio 已经被盖住。请改成 import _root_.zio，或把 zio 的 import 挪到它前面。",
      )
    }
  }

  def chatInfoNone(path: String, source: String, masked: String, out: ListBuffer[LessonScan.Finding]): Unit = {
    val file = path.split('/').last
    if (file != "ChatInfo.scala") return
    val obj = LessonScanText.findWord(masked, "object ChatInfo")
    if (obj < 0) return
    val brace = masked.indexOf('{', obj)
    if (brace < 0) return
    val close = LessonScanText.matchingBrace(masked, brace)
    val bodyEnd = math.max(brace + 1, close - 1)
    val defs = LessonScanText.DefStart.findAllMatchIn(masked.substring(brace + 1, bodyEnd)).map(m => brace + 1 + m.start).toList
    defs.zipWithIndex.foreach { case (defAt, idx) =>
      val regionEnd = if (idx + 1 < defs.length) defs(idx + 1) else bodyEnd
      val eq = LessonScanText.findEq(masked, defAt, regionEnd)
      if (eq > defAt) {
        val signature = masked.substring(defAt, eq)
        if (signature.contains("Option[")) {
          val bodyFrom = eq + 1
          LessonScanText.NoneWord.findAllMatchIn(masked.substring(bodyFrom, regionEnd)).foreach { m =>
            val at = bodyFrom + m.start
            if (!LessonScanText.keywordBefore(masked, at, "object"))
              out += LessonScan.Finding(
                path,
                LessonScanText.lineOf(source, at),
                "chatinfo-none",
                "ChatInfo 的伴生对象里，Option 的空值要写 Option.empty 或 scala.None。裸 None 会指到 ChatInfo.None。",
              )
          }
        }
      }
    }
  }

  def h2Findings(path: String, source: String): List[LessonScan.Finding] = {
    val hasH2 = LessonScanText.H2Url.findFirstIn(source).nonEmpty
    val touchesVariables = LessonScanText.VariablesSql.findFirstIn(source).nonEmpty
    if (hasH2 && touchesVariables && !source.contains("NON_KEYWORDS=VALUE,TYPE")) {
      val at = LessonScanText.H2Url.findFirstMatchIn(source).get.start
      List(LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, at),
        "h2-non-keywords",
        "H2 开了 PostgreSQL 模式时，value 和 type 是关键字。碰 variables 表的 URL 要带上 NON_KEYWORDS=VALUE,TYPE。",
      ))
    } else Nil
  }

  def mozjpegFindings(path: String, source: String): List[LessonScan.Finding] = {
    val keg = "/opt/homebrew/opt/mozjpeg/bin/cjpeg"
    val kegAt = source.indexOf(keg)
    val bareAt = source.indexOf("\"cjpeg\"")
    if (kegAt < 0)
      List(LessonScan.Finding(
        path,
        1,
        "mozjpeg-path",
        "看图压图要先找 Homebrew 的 cjpeg（" + keg + "）。只靠 PATH 时，keg-only 的 mozjpeg 找不到。",
      ))
    else if (bareAt >= 0 && bareAt < kegAt)
      List(LessonScan.Finding(
        path,
        LessonScanText.lineOf(source, bareAt),
        "mozjpeg-path",
        "PATH 里的 cjpeg 排到了 Homebrew keg 前面。keg-only 的 mozjpeg 不在 PATH 里。",
      ))
    else Nil
  }

  def flywayFindings(path: String, source: String): List[LessonScan.Finding] = {
    val missing = List(
      "flywayMigrate" -> source.contains("flywayMigrate := Def.uncached"),
      "flywayClean" -> source.contains("flywayClean := Def.uncached"),
    ).collect { case (name, false) => name }
    if (missing.isEmpty) Nil
    else List(LessonScan.Finding(
      path,
      1,
      "sbt-uncached",
      missing.mkString("、") + " 要写成 Def.uncached。sbt 2 里碰 classpath 的任务不这样包，会拿错上一次的结果。",
    ))
  }

  def buildFindings(path: String, source: String): List[LessonScan.Finding] = {
    val out = ListBuffer.empty[LessonScan.Finding]
    val preamble = source.split("(?m)^lazy val ").headOption.getOrElse(source)
    if (!preamble.contains("\"-source:3.0-migration\""))
      out += LessonScan.Finding(path, 1, "scala3-flags", "ThisBuild 要留着 -source:3.0-migration，jam_self 还在用这套语法。")
    val oneBot = LessonScanText.sliceBetween(source, "lazy val one_bot_runtime", List("lazy val jam_self"))
    if (!oneBot.contains("scalacOptions --= Seq(\"-source:3.0-migration\")"))
      out += LessonScan.Finding(path, 1, "scala3-flags", "one_bot_runtime 必须去掉 -source:3.0-migration，否则 zio-blocks-next 的 given 和 derives 编不过。")
    if (!oneBot.contains("scalacOptions += \"-experimental\""))
      out += LessonScan.Finding(path, 1, "scala3-flags", "one_bot_runtime 必须加上 -experimental。")
    val jamSelf = LessonScanText.sliceBetween(source, "lazy val jam_self", List("def jamPlugin"))
    if (!jamSelf.contains("scalacOptions += \"-experimental\""))
      out += LessonScan.Finding(path, 1, "scala3-flags", "jam_self 依赖 one_bot_runtime，必须加上 -experimental。")
    if (jamSelf.contains("scalacOptions --= Seq(\"-source:3.0-migration\")"))
      out += LessonScan.Finding(path, 1, "scala3-flags", "jam_self 还要留着 -source:3.0-migration，不能在这个模块里去掉。")
    val plugin = LessonScanText.sliceBetween(source, "def jamPlugin", List("lazy val cool_apis"))
    if (!plugin.contains("scalacOptions += \"-experimental\""))
      out += LessonScan.Finding(path, 1, "scala3-flags", "插件工程必须加上 -experimental。")
    if (!source.contains("installDist := Def.uncached"))
      out += LessonScan.Finding(path, 1, "sbt-uncached", "installDist 要写成 Def.uncached。sbt 2 里返回目录的任务不这样包，会写到错的 target。")
    out.toList
  }
}
