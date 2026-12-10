package o.lartifa.jam.sourcecheck

import java.nio.file.{Files, Path}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/**
 * 把 AGENTS.md 里能靠文本判断的旧写法扫出来。
 * `sbt test` / `sbt testFull` 会跑 [[LessonScanSpec]]。
 */
object LessonScan {

  final case class Finding(path: String, line: Int, rule: String, detail: String) {
    def message: String =
      path + ":" + line.toString + " [" + rule + "] " + detail
  }

  def render(found: List[Finding]): String = {
    val body = found.map(_.message).mkString("\n")
    "发现 " + found.size.toString + " 处旧写法。\n" + body
  }

  def findingsIn(path: String, source: String): List[Finding] = {
    val norm = path.replace('\\', '/')
    val out = ListBuffer.empty[Finding]
    if (norm.endsWith(".scala")) {
      walk(norm, source, 0, source.length, out)
      scanMaskedScala(norm, source, out)
      out ++= h2Findings(norm, source)
    } else if (norm.endsWith(".java")) {
      scanMaskedJava(norm, source, out)
    }
    if (norm == "build.sbt" || norm.endsWith("/build.sbt")) out ++= buildFindings(norm, source)
    if (norm.endsWith("/FlywayTasks.scala") || norm == "FlywayTasks.scala") out ++= flywayFindings(norm, source)
    if (norm.endsWith("/VisionMozJpeg.scala") || norm == "VisionMozJpeg.scala") out ++= mozjpegFindings(norm, source)
    out.toList
  }

  def scanRepo(root: Path = repoRoot()): List[Finding] = {
    val sources = sourceFiles(root).flatMap { p =>
      val rel = root.relativize(p).toString.replace('\\', '/')
      findingsIn(rel, Files.readString(p))
    }
    val build = root.resolve("build.sbt")
    val buildFound =
      if (Files.isRegularFile(build)) findingsIn("build.sbt", Files.readString(build))
      else Nil
    (sources ++ buildFound).sortBy(f => (f.path, f.line, f.rule))
  }

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).find { p =>
      Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("jam_self"))
    }.getOrElse {
      throw new IllegalStateException(s"找不到仓库根目录，从 $start 往上没有同时包含 build.sbt 和 jam_self 的目录")
    }
  }

  private def sourceFiles(root: Path): List[Path] = {
    val bases = List(
      root.resolve("jam_self"),
      root.resolve("jam_utils"),
      root.resolve("one_bot_runtime"),
      root.resolve("plugins"),
      root.resolve("project"),
    )
    bases.filter(Files.isDirectory(_)).flatMap { base =>
      Files.walk(base).iterator().asScala.filter { p =>
        if (!Files.isRegularFile(p)) false
        else {
          val rel = root.relativize(p).toString.replace('\\', '/')
          val name = p.getFileName.toString
          (name.endsWith(".scala") || name.endsWith(".java")) &&
            name != "Playground.scala" &&
            !rel.contains("/target/")
        }
      }.toList
    }
  }

  private def migrationModule(path: String): Boolean = {
    val p = path.replace('\\', '/')
    p.endsWith(".scala") &&
      (p.startsWith("jam_self/") || p.startsWith("jam_utils/") || p.startsWith("plugins/"))
  }

  private def walk(
    path: String,
    source: String,
    from: Int,
    until: Int,
    out: ListBuffer[Finding],
  ): Unit = {
    var i = from
    val n = math.min(until, source.length)
    while (i < n) {
      if (source.startsWith("//", i)) {
        val nl = boundedIndex(source, "\n", i, n)
        i = if (nl < 0) n else nl + 1
      } else if (source.startsWith("/*", i)) {
        val end = boundedIndex(source, "*/", i + 2, n)
        i = if (end < 0) n else end + 2
      } else if (source.charAt(i) == '"') {
        if (isInterpolator(source, i)) i = scanInterpolator(path, source, i, out)
        else i = skipLiteral(source, i)
      } else if (source.charAt(i) == '\'') {
        i = skipChar(source, i)
      } else i += 1
    }
  }

  private def scanInterpolator(path: String, source: String, quoteAt: Int, out: ListBuffer[Finding]): Int = {
    val name = interpolatorName(source, quoteAt)
    val triple = source.startsWith("\"\"\"", quoteAt)
    val n = source.length
    var i = quoteAt + (if (triple) 3 else 1)
    while (i < n) {
      if (triple && source.startsWith("\"\"\"", i)) return i + 3
      if (!triple && source.charAt(i) == '\\') {
        if (name == "sql" && (source.startsWith("\\\"type\\\"", i) || source.startsWith("\\\"value\\\"", i)))
          out += quotedIdent(path, source, i)
        i = math.min(n, i + 2)
      } else if (!triple && source.charAt(i) == '"') return i + 1
      else if (source.charAt(i) == '$' && i + 1 < n) {
        val nxt = source.charAt(i + 1)
        if (nxt == '$') i += 2
        else if (nxt == '{') {
          val close = matchingBrace(source, i + 1)
          walk(path, source, i + 2, math.max(i + 2, close - 1), out)
          i = close
        } else {
          val (ident, next) = readIdent(source, i + 1)
          if (ident.nonEmpty && containsHan(ident)) out += hanIdent(path, source, i, ident)
          i = if (ident.isEmpty) i + 1 else next
        }
      } else {
        if (triple && name == "sql" && (source.startsWith("\"type\"", i) || source.startsWith("\"value\"", i)))
          out += quotedIdent(path, source, i)
        i += 1
      }
    }
    n
  }

  private def hanIdent(path: String, source: String, at: Int, ident: String): Finding = {
    val ascii = ident.takeWhile(c => c <= '~' && (c.isLetter || c.isDigit || c == '_'))
    val suggest =
      if (ascii.nonEmpty) "${" + ascii + "}" + ident.drop(ascii.length)
      else "${变量名}" + ident
    Finding(
      path,
      lineOf(source, at),
      "interp-cjk",
      "字符串插值写成了 $" + ident + "，汉字被收进变量名。应写成 " + suggest,
    )
  }

  private def quotedIdent(path: String, source: String, at: Int): Finding =
    Finding(
      path,
      lineOf(source, at),
      "h2-quoted-ident",
      "sql 插值里给 type 或 value 加了引号。三重引号会变成两个引号，H2 语法直接坏掉。列名不要加引号，和 Flyway 一样。",
    )

  private def scanMaskedScala(path: String, source: String, out: ListBuffer[Finding]): Unit = {
    val masked = maskNonCode(source)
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

  private def scanMaskedJava(path: String, source: String, out: ListBuffer[Finding]): Unit = {
    val masked = maskNonCode(source)
    coloredEnv(path, source, masked, out)
    fromUrl(path, source, masked, out)
  }

  private def coloredEnv(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    Colored.findAllMatchIn(masked).foreach { m =>
      out += Finding(
        path,
        lineOf(source, m.start),
        "hylogger-console",
        "不要用 HyLogger 的 ConsoleColoredEnv。它依赖旧 jansi，在 Apple Silicon 上会 UnsatisfiedLinkError。请用 ConsoleEnv。",
      )
    }
  }

  private def fromUrl(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    FromUrl.findAllMatchIn(masked).foreach { m =>
      out += Finding(
        path,
        lineOf(source, m.start),
        "transactor-from-url",
        "不要用 TransactorZIO.fromUrl。H2 测试里会偶发找不到驱动。请用 HikariDataSource 和 TransactorZIO.fromDataSource。",
      )
    }
  }

  private def tupled(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    Tupled.findAllMatchIn(masked).foreach { m =>
      out += Finding(
        path,
        lineOf(source, m.start),
        "slick-tupled",
        "Slick 生成的 Row.tupled 在 Scala 3 里不存在。改成 Row.apply.tupled。",
      )
    }
  }

  private def givenDefs(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    GivenWord.findAllMatchIn(masked).foreach { m =>
      out += Finding(
        path,
        lineOf(source, m.start),
        "migration-given",
        "这个模块还开着 -source:3.0-migration，given 会编不过。Conversion 用 implicit def，Schema 用 implicit val。",
      )
    }
  }

  private def enumDefs(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    EnumDef.findAllMatchIn(masked).foreach { m =>
      out += Finding(
        path,
        lineOf(source, m.start),
        "migration-enum",
        "这个模块还开着 -source:3.0-migration，enum 是非法定义。改成 sealed trait，case object 放在 object 里。",
      )
    }
  }

  private def blocksSql(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    val stars = SqlStar.findAllMatchIn(masked).toList
    if (stars.isEmpty) return
    if (SchemaDerived.findFirstMatchIn(masked).nonEmpty)
      out += Finding(
        path,
        lineOf(source, SchemaDerived.findFirstMatchIn(masked).get.start),
        "blocks-sql-schema",
        "这个文件已经 import 了 zio.blocks.sql.*，不要再写 Schema.derived。把 Record 放到 database 包的单独文件，用 implicit val。",
      )
    val after = stars.map(_.end).max
    ZioUpper.findAllMatchIn(masked.substring(after)).foreach { m =>
      val at = after + m.start
      if (!rootPrefixed(masked, at) && !lineHasImport(masked, at))
        out += Finding(
          path,
          lineOf(source, at),
          "blocks-sql-shadow",
          "import zio.blocks.sql.* 之后，zio." + m.group(1) + " 会指到 zio.blocks.sql.zio。类型用未限定名，或写成 _root_.zio." + m.group(1) + "。",
        )
    }
    ImportZio.findAllMatchIn(masked.substring(after)).foreach { m =>
      val at = after + m.start
      out += Finding(
        path,
        lineOf(source, at),
        "blocks-sql-shadow",
        "import zio.blocks.sql.* 之后不要再 import zio。名字 zio 已经被盖住。请改成 import _root_.zio，或把 zio 的 import 挪到它前面。",
      )
    }
  }

  private def chatInfoNone(path: String, source: String, masked: String, out: ListBuffer[Finding]): Unit = {
    val file = path.split('/').last
    if (file != "ChatInfo.scala") return
    val obj = findWord(masked, "object ChatInfo")
    if (obj < 0) return
    val brace = masked.indexOf('{', obj)
    if (brace < 0) return
    val close = matchingBrace(masked, brace)
    val bodyEnd = math.max(brace + 1, close - 1)
    val defs = DefStart.findAllMatchIn(masked.substring(brace + 1, bodyEnd)).map(m => brace + 1 + m.start).toList
    defs.zipWithIndex.foreach { case (defAt, idx) =>
      val regionEnd = if (idx + 1 < defs.length) defs(idx + 1) else bodyEnd
      val eq = findEq(masked, defAt, regionEnd)
      if (eq > defAt) {
        val signature = masked.substring(defAt, eq)
        if (signature.contains("Option[")) {
          val bodyFrom = eq + 1
          NoneWord.findAllMatchIn(masked.substring(bodyFrom, regionEnd)).foreach { m =>
            val at = bodyFrom + m.start
            if (!keywordBefore(masked, at, "object"))
              out += Finding(
                path,
                lineOf(source, at),
                "chatinfo-none",
                "ChatInfo 的伴生对象里，Option 的空值要写 Option.empty 或 scala.None。裸 None 会指到 ChatInfo.None。",
              )
          }
        }
      }
    }
  }

  private def h2Findings(path: String, source: String): List[Finding] = {
    val hasH2 = H2Url.findFirstIn(source).nonEmpty
    val touchesVariables = VariablesSql.findFirstIn(source).nonEmpty
    if (hasH2 && touchesVariables && !source.contains("NON_KEYWORDS=VALUE,TYPE")) {
      val at = H2Url.findFirstMatchIn(source).get.start
      List(Finding(
        path,
        lineOf(source, at),
        "h2-non-keywords",
        "H2 开了 PostgreSQL 模式时，value 和 type 是关键字。碰 variables 表的 URL 要带上 NON_KEYWORDS=VALUE,TYPE。",
      ))
    } else Nil
  }

  private def mozjpegFindings(path: String, source: String): List[Finding] = {
    val keg = "/opt/homebrew/opt/mozjpeg/bin/cjpeg"
    val kegAt = source.indexOf(keg)
    val bareAt = source.indexOf("\"cjpeg\"")
    if (kegAt < 0)
      List(Finding(
        path,
        1,
        "mozjpeg-path",
        "看图压图要先找 Homebrew 的 cjpeg（" + keg + "）。只靠 PATH 时，keg-only 的 mozjpeg 找不到。",
      ))
    else if (bareAt >= 0 && bareAt < kegAt)
      List(Finding(
        path,
        lineOf(source, bareAt),
        "mozjpeg-path",
        "PATH 里的 cjpeg 排到了 Homebrew keg 前面。keg-only 的 mozjpeg 不在 PATH 里。",
      ))
    else Nil
  }

  private def flywayFindings(path: String, source: String): List[Finding] = {
    val missing = List(
      "flywayMigrate" -> source.contains("flywayMigrate := Def.uncached"),
      "flywayClean" -> source.contains("flywayClean := Def.uncached"),
    ).collect { case (name, false) => name }
    if (missing.isEmpty) Nil
    else List(Finding(
      path,
      1,
      "sbt-uncached",
      missing.mkString("、") + " 要写成 Def.uncached。sbt 2 里碰 classpath 的任务不这样包，会拿错上一次的结果。",
    ))
  }

  private def buildFindings(path: String, source: String): List[Finding] = {
    val out = ListBuffer.empty[Finding]
    val preamble = source.split("(?m)^lazy val ").headOption.getOrElse(source)
    if (!preamble.contains("\"-source:3.0-migration\""))
      out += Finding(path, 1, "scala3-flags", "ThisBuild 要留着 -source:3.0-migration，jam_self 还在用这套语法。")
    val oneBot = sliceBetween(source, "lazy val one_bot_runtime", List("lazy val jam_self"))
    if (!oneBot.contains("scalacOptions --= Seq(\"-source:3.0-migration\")"))
      out += Finding(path, 1, "scala3-flags", "one_bot_runtime 必须去掉 -source:3.0-migration，否则 zio-blocks-next 的 given 和 derives 编不过。")
    if (!oneBot.contains("scalacOptions += \"-experimental\""))
      out += Finding(path, 1, "scala3-flags", "one_bot_runtime 必须加上 -experimental。")
    val jamSelf = sliceBetween(source, "lazy val jam_self", List("def jamPlugin"))
    if (!jamSelf.contains("scalacOptions += \"-experimental\""))
      out += Finding(path, 1, "scala3-flags", "jam_self 依赖 one_bot_runtime，必须加上 -experimental。")
    if (jamSelf.contains("scalacOptions --= Seq(\"-source:3.0-migration\")"))
      out += Finding(path, 1, "scala3-flags", "jam_self 还要留着 -source:3.0-migration，不能在这个模块里去掉。")
    val plugin = sliceBetween(source, "def jamPlugin", List("lazy val cool_apis"))
    if (!plugin.contains("scalacOptions += \"-experimental\""))
      out += Finding(path, 1, "scala3-flags", "插件工程必须加上 -experimental。")
    if (!source.contains("installDist := Def.uncached"))
      out += Finding(path, 1, "sbt-uncached", "installDist 要写成 Def.uncached。sbt 2 里返回目录的任务不这样包，会写到错的 target。")
    out.toList
  }

  private def sliceBetween(text: String, start: String, endMarkers: List[String]): String = {
    val i = text.indexOf(start)
    if (i < 0) ""
    else {
      val rest = text.substring(i + start.length)
      val cuts = endMarkers.flatMap { m =>
        val j = rest.indexOf(m)
        if (j < 0) None else Some(j)
      }
      val cut = if (cuts.isEmpty) rest.length else cuts.min
      rest.substring(0, cut)
    }
  }

  private def maskNonCode(source: String): String = {
    val sb = new StringBuilder(source)
    var i = 0
    val n = source.length
    while (i < n) {
      if (source.startsWith("//", i)) {
        val nl = source.indexOf('\n', i)
        val end = if (nl < 0) n else nl
        blank(sb, i, end)
        i = end
      } else if (source.startsWith("/*", i)) {
        val endC = source.indexOf("*/", i + 2)
        val end = if (endC < 0) n else endC + 2
        blank(sb, i, end)
        i = end
      } else if (source.charAt(i) == '"') {
        val end = skipLiteral(source, i)
        blank(sb, i, end)
        i = if (end > i) end else i + 1
      } else if (source.charAt(i) == '\'') {
        val end = skipChar(source, i)
        blank(sb, i, end)
        i = if (end > i) end else i + 1
      } else i += 1
    }
    sb.toString
  }

  private def skipLiteral(source: String, quoteAt: Int): Int = {
    val interp = isInterpolator(source, quoteAt)
    val triple = source.startsWith("\"\"\"", quoteAt)
    val n = source.length
    var i = quoteAt + (if (triple) 3 else 1)
    while (i < n) {
      if (triple && source.startsWith("\"\"\"", i)) return i + 3
      if (!triple && source.charAt(i) == '\\') i = math.min(n, i + 2)
      else if (!triple && source.charAt(i) == '"') return i + 1
      else if (interp && source.charAt(i) == '$' && i + 1 < n && source.charAt(i + 1) == '{')
        i = matchingBrace(source, i + 1)
      else i += 1
    }
    n
  }

  private def matchingBrace(source: String, open: Int): Int = {
    var depth = 0
    var i = open
    val n = source.length
    while (i < n) {
      if (source.startsWith("//", i)) {
        val nl = source.indexOf('\n', i)
        i = if (nl < 0) n else nl + 1
      } else if (source.startsWith("/*", i)) {
        val end = source.indexOf("*/", i + 2)
        i = if (end < 0) n else end + 2
      } else if (source.charAt(i) == '"') {
        val end = skipLiteral(source, i)
        i = if (end > i) end else i + 1
      } else if (source.charAt(i) == '\'') {
        val end = skipChar(source, i)
        i = if (end > i) end else i + 1
      } else if (source.charAt(i) == '{') {
        depth += 1
        i += 1
      } else if (source.charAt(i) == '}') {
        depth -= 1
        i += 1
        if (depth == 0) return i
      } else i += 1
    }
    n
  }

  private def skipChar(source: String, i: Int): Int = {
    val n = source.length
    var j = i + 1
    if (j < n && source.charAt(j) == '\\') {
      j += 1
      while (j < n && source.charAt(j) != '\'') j += 1
      if (j < n) j + 1 else n
    } else if (j + 1 < n && source.charAt(j + 1) == '\'') j + 2
    else i + 1
  }

  private def readIdent(source: String, at: Int): (String, Int) = {
    val n = source.length
    if (at >= n) ("", at)
    else if (source.charAt(at) == '`') {
      val end = source.indexOf('`', at + 1)
      if (end < 0) ("", at)
      else (source.substring(at + 1, end), end + 1)
    } else {
      val cp0 = source.codePointAt(at)
      if (!(cp0 == '_'.toInt || Character.isLetter(cp0))) ("", at)
      else {
        var i = at + Character.charCount(cp0)
        while (i < n) {
          val cp = source.codePointAt(i)
          if (cp == '_'.toInt || Character.isLetter(cp) || Character.isDigit(cp))
            i += Character.charCount(cp)
          else return (source.substring(at, i), i)
        }
        (source.substring(at, i), i)
      }
    }
  }

  private def containsHan(ident: String): Boolean = {
    var i = 0
    while (i < ident.length) {
      val cp = ident.codePointAt(i)
      if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
      i += Character.charCount(cp)
    }
    false
  }

  private def interpolatorName(source: String, quoteAt: Int): String = {
    var i = quoteAt - 1
    while (i >= 0 && isIdentChar(source.charAt(i))) i -= 1
    if (i + 1 >= quoteAt) "" else source.substring(i + 1, quoteAt)
  }

  private def isInterpolator(source: String, quoteAt: Int): Boolean =
    quoteAt > 0 && isIdentChar(source.charAt(quoteAt - 1))

  private def isIdentChar(c: Char): Boolean =
    c == '_' || Character.isLetter(c) || Character.isDigit(c)

  private def findEq(masked: String, from: Int, until: Int): Int = {
    var depth = 0
    var i = from
    while (i < until) {
      val c = masked.charAt(i)
      if (c == '(' || c == '[' || c == '{') depth += 1
      else if ((c == ')' || c == ']' || c == '}') && depth > 0) depth -= 1
      else if (c == '=' && depth == 0 && (i + 1 >= until || masked.charAt(i + 1) != '=')) return i
      i += 1
    }
    -1
  }

  private def findWord(text: String, word: String): Int = {
    var from = 0
    while (from >= 0 && from < text.length) {
      val i = text.indexOf(word, from)
      if (i < 0) return -1
      val after = i + word.length
      val prevOk = i == 0 || !isIdentChar(text.charAt(i - 1))
      val nextOk = after >= text.length || !isIdentChar(text.charAt(after))
      if (prevOk && nextOk) return i
      from = i + 1
    }
    -1
  }

  private def keywordBefore(text: String, at: Int, word: String): Boolean = {
    var i = at - 1
    while (i >= 0 && text.charAt(i).isWhitespace) i -= 1
    val start = i - word.length + 1
    if (start < 0) false
    else {
      val prevOk = start == 0 || !isIdentChar(text.charAt(start - 1))
      prevOk && text.startsWith(word, start)
    }
  }

  private def rootPrefixed(text: String, at: Int): Boolean =
    at >= 7 && text.startsWith("_root_.", at - 7)

  private def lineHasImport(text: String, at: Int): Boolean = {
    val lineStart = text.lastIndexOf('\n', math.max(0, at - 1)) + 1
    val lineEndNl = text.indexOf('\n', at)
    val lineEnd = if (lineEndNl < 0) text.length else lineEndNl
    text.substring(lineStart, lineEnd).contains("import ")
  }

  private def blank(sb: StringBuilder, from: Int, until: Int): Unit = {
    var i = from
    val end = math.min(until, sb.length)
    while (i < end) {
      if (sb.charAt(i) != '\n') sb.setCharAt(i, ' ')
      i += 1
    }
  }

  private def boundedIndex(source: String, target: String, from: Int, until: Int): Int = {
    val j = source.indexOf(target, from)
    if (j < 0 || j >= until) -1 else j
  }

  private def lineOf(source: String, index: Int): Int = {
    var n = 1
    var i = 0
    val stop = math.min(math.max(index, 0), source.length)
    while (i < stop) {
      if (source.charAt(i) == '\n') n += 1
      i += 1
    }
    n
  }

  private val Colored = """(?<![A-Za-z0-9_])ConsoleColoredEnv(?![A-Za-z0-9_])""".r
  private val FromUrl = """(?<![A-Za-z0-9_])TransactorZIO\.fromUrl(?![A-Za-z0-9_])""".r
  private val Tupled = """(?<!apply)\.tupled\b""".r
  private val GivenWord = """\bgiven\b""".r
  private val EnumDef = """(?m)^[ \t]*enum\b""".r
  private val SqlStar = """import\s+zio\.blocks\.sql\.(?:\*|_)""".r
  private val ZioUpper = """(?<![A-Za-z0-9_])zio\.([A-Z][A-Za-z0-9_]*)""".r
  private val ImportZio = """(?m)^[ \t]*import\s+zio\b""".r
  private val SchemaDerived = """(?<![A-Za-z0-9_])Schema\.derived\b""".r
  private val DefStart = """(?m)^[ \t]*(?:(?:private|protected|override|final|implicit|inline|abstract)[ \t]+)*def\b""".r
  private val NoneWord = """(?<![A-Za-z0-9_.])None(?![A-Za-z0-9_])""".r
  private val H2Url = """(?i)jdbc:h2:""".r
  private val VariablesSql = """(?i)\b(?:create\s+table|update|insert\s+into|into|from|join)\s+variables\b""".r
}
