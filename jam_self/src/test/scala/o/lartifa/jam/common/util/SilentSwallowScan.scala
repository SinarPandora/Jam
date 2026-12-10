package o.lartifa.jam.common.util

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
 * 源码扫描：拦住 `catchAll(_ => 默认值)` 以及 `recover { case _ => ... }` 这类把错误丢掉的写法。
 * 失败信息会点名 [[LoggedFallback.orLogDefault]]。
 */
object SilentSwallowScan {

  final case class Finding(path: String, line: Int, method: String, snippet: String) {
    def message: String =
      s"$path:$line  .$method 把错误丢掉了（$snippet）。请改成 orLogDefault(场景名, 默认值)（o.lartifa.jam.common.util.LoggedFallback），用 catchAllCause 记下原因再回退。"
  }

  private val Methods: List[String] = List(
    "catchAllCause",
    "catchSomeCause",
    "catchAllDefect",
    "catchSomeDefect",
    "catchAllTrace",
    "catchSomeTrace",
    "recoverWith",
    "catchAll",
    "catchSome",
    "recover",
  )

  def render(found: List[Finding]): String = {
    val body = found.map(_.message).mkString("\n")
    s"""发现 ${found.size} 处静默吞错。请改成 orLogDefault(场景名, 默认值)（o.lartifa.jam.common.util.LoggedFallback）。它用 catchAllCause 把失败和缺陷（含 Die）记进日志，再回退到原来的默认值。
       |$body""".stripMargin
  }

  def findingsIn(path: String, source: String): List[Finding] = {
    val n = source.length
    val out = List.newBuilder[Finding]
    var i = 0
    while (i < n) {
      if (source.startsWith("//", i)) {
        val nl = source.indexOf('\n', i)
        i = if (nl < 0) n else nl
      } else if (source.startsWith("/*", i)) {
        val end = source.indexOf("*/", i + 2)
        i = if (end < 0) n else end + 2
      } else if (source.charAt(i) == '"' || source.charAt(i) == '\'') {
        i = skipString(source, i)
      } else if (source.charAt(i) == '.') {
        matchMethod(source, i + 1) match {
          case Some((name, after)) =>
            var k = after
            while (k < n && (source.charAt(k) == ' ' || source.charAt(k) == '\t' || source.charAt(k) == '\r' || source.charAt(k) == '\n'))
              k += 1
            if (k < n && (source.charAt(k) == '(' || source.charAt(k) == '{')) {
              val end = parseBlock(source, k)
              val inner = source.substring(k + 1, Math.max(k + 1, end - 1))
              if (handlerDiscards(inner)) {
                val line = lineOf(source, i)
                val snippet = source.split('\n')(line - 1).trim.take(160)
                out += Finding(path, line, name, snippet)
              }
              i = end
            } else i += 1
          case None =>
            i += 1
        }
      } else i += 1
    }
    out.result()
  }

  def scanMainSources(root: Path = repoRoot()): List[Finding] = {
    val bases = List(
      root.resolve("jam_self/src/main/scala"),
      root.resolve("one_bot_runtime/src/main/scala"),
      root.resolve("jam_utils/src/main/scala"),
      root.resolve("plugins"),
    )
    bases.filter(Files.isDirectory(_)).flatMap { base =>
      Files.walk(base).iterator().asScala
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".scala"))
        .filter(p => p.toString.replace('\\', '/').contains("/src/main/scala/"))
        .toList
        .sortBy(_.toString)
        .flatMap { p =>
          val rel = root.relativize(p).toString.replace('\\', '/')
          val source = Files.readString(p)
          findingsIn(rel, source)
        }
    }
  }

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).find { p =>
      Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("jam_self"))
    }.getOrElse {
      throw new IllegalStateException(s"找不到仓库根目录，从 $start 往上没有同时包含 build.sbt 和 jam_self 的目录")
    }
  }

  private def matchMethod(source: String, at: Int): Option[(String, Int)] =
    Methods.collectFirst {
      case name if source.startsWith(name, at) && !identChar(charAt(source, at + name.length)) =>
        name -> (at + name.length)
    }

  private def handlerDiscards(inner: String): Boolean = {
    val cases = splitCases(inner)
    val parts =
      if (cases.nonEmpty) cases
      else {
        val arrow = depth0Arrow(inner)
        if (arrow < 0) Nil
        else List(inner.substring(0, arrow).trim -> inner.substring(arrow + 2))
      }
    parts.exists { case (pattern0, body) =>
      val pattern = unwrapParens(pattern0.trim)
      if (pattern == "_" || WildcardTyped.matches(pattern)) true
      else
        Ident.findPrefixMatchOf(pattern) match {
          case Some(m) if m.group(1) != "_" =>
            val name = m.group(1)
            val rest = pattern.substring(m.end)
            !referenced(name, body) && !referenced(name, rest)
          case _ =>
            true
        }
    }
  }

  private val WildcardTyped = """_\s*:\s*.+""".r
  private val Ident = """([A-Za-z_][A-Za-z0-9_]*)""".r
  private val Word = """\b([A-Za-z_][A-Za-z0-9_]*)\b""".r

  private def referenced(name: String, text: String): Boolean =
    Word.findAllMatchIn(text).exists(_.group(1) == name)

  private def unwrapParens(pattern: String): String = {
    if (pattern.startsWith("(") && pattern.endsWith(")")) {
      val inner = pattern.substring(1, pattern.length - 1)
      val end = parseBlock(pattern, 0)
      if (end == pattern.length) inner.trim else pattern
    } else pattern
  }

  private def splitCases(inner: String): List[(String, String)] = {
    val n = inner.length
    val starts = List.newBuilder[Int]
    val stack = scala.collection.mutable.ArrayBuffer.empty[Char]
    var j = 0
    while (j < n) {
      if (inner.startsWith("//", j)) {
        val nl = inner.indexOf('\n', j)
        j = if (nl < 0) n else nl
      } else if (inner.startsWith("/*", j)) {
        val end = inner.indexOf("*/", j + 2)
        j = if (end < 0) n else end + 2
      } else if (j < n && (inner.charAt(j) == '"' || inner.charAt(j) == '\'')) {
        j = skipString(inner, j)
      } else {
        val ch = inner.charAt(j)
        if (ch == '(' || ch == '{' || ch == '[') {
          stack += ch
          j += 1
        } else if ((ch == ')' || ch == '}' || ch == ']') && stack.nonEmpty && closes(stack.last, ch)) {
          stack.dropRightInPlace(1)
          j += 1
        } else if (stack.isEmpty && inner.startsWith("case", j) && (j == 0 || !identChar(inner.charAt(j - 1)))) {
          val after = j + 4
          if (after >= n || !identChar(inner.charAt(after))) {
            starts += j
            j = after
          } else j += 1
        } else j += 1
      }
    }
    val idxs = starts.result()
    idxs.zipWithIndex.map { case (start, idx) =>
      val end = if (idx + 1 < idxs.length) idxs(idx + 1) else n
      val chunk = inner.substring(start + 4, end)
      val arrow = depth0Arrow(chunk)
      if (arrow < 0) chunk.trim -> ""
      else chunk.substring(0, arrow).trim -> chunk.substring(arrow + 2)
    }
  }

  private def depth0Arrow(s: String): Int = {
    val n = s.length
    val stack = scala.collection.mutable.ArrayBuffer.empty[Char]
    var j = 0
    while (j < n) {
      if (s.startsWith("//", j)) {
        val nl = s.indexOf('\n', j)
        j = if (nl < 0) n else nl
      } else if (s.startsWith("/*", j)) {
        val end = s.indexOf("*/", j + 2)
        j = if (end < 0) n else end + 2
      } else if (s.charAt(j) == '"' || s.charAt(j) == '\'') {
        j = skipString(s, j)
      } else {
        val ch = s.charAt(j)
        if (ch == '(' || ch == '{' || ch == '[') {
          stack += ch
          j += 1
        } else if ((ch == ')' || ch == '}' || ch == ']') && stack.nonEmpty && closes(stack.last, ch)) {
          stack.dropRightInPlace(1)
          j += 1
        } else if (stack.isEmpty && s.startsWith("=>", j)) return j
        else j += 1
      }
    }
    -1
  }

  private def parseBlock(source: String, i: Int): Int = {
    val n = source.length
    val stack = scala.collection.mutable.ArrayBuffer.empty[Char]
    stack += source.charAt(i)
    var j = i + 1
    while (j < n && stack.nonEmpty) {
      if (source.startsWith("//", j)) {
        val nl = source.indexOf('\n', j)
        j = if (nl < 0) n else nl
      } else if (source.startsWith("/*", j)) {
        val end = source.indexOf("*/", j + 2)
        j = if (end < 0) n else end + 2
      } else if (source.charAt(j) == '"' || source.charAt(j) == '\'') {
        j = skipString(source, j)
      } else {
        val ch = source.charAt(j)
        if (ch == '(' || ch == '{' || ch == '[') {
          stack += ch
          j += 1
        } else if ((ch == ')' || ch == '}' || ch == ']') && closes(stack.last, ch)) {
          stack.dropRightInPlace(1)
          j += 1
        } else j += 1
      }
    }
    j
  }

  private def skipString(source: String, i: Int): Int = {
    val n = source.length
    if (source.startsWith("\"\"\"", i)) {
      val j = source.indexOf("\"\"\"", i + 3)
      if (j < 0) n else j + 3
    } else if (source.charAt(i) == '"') {
      var j = i + 1
      while (j < n) {
        if (source.charAt(j) == '\\') j += 2
        else if (source.charAt(j) == '"') return j + 1
        else j += 1
      }
      n
    } else if (source.charAt(i) == '\'') {
      var j = i + 1
      while (j < n) {
        if (source.charAt(j) == '\\') j += 2
        else if (source.charAt(j) == '\'') return j + 1
        else j += 1
      }
      n
    } else i + 1
  }

  private def lineOf(source: String, index: Int): Int = {
    var n = 1
    var i = 0
    val stop = Math.min(index, source.length)
    while (i < stop) {
      if (source.charAt(i) == '\n') n += 1
      i += 1
    }
    n
  }

  private def identChar(c: Char): Boolean =
    c == '_' || c.isLetterOrDigit

  private def charAt(source: String, i: Int): Char =
    if (i >= 0 && i < source.length) source.charAt(i) else '\u0000'

  private def closes(open: Char, close: Char): Boolean =
    (open == '(' && close == ')') || (open == '{' && close == '}') || (open == '[' && close == ']')
}
