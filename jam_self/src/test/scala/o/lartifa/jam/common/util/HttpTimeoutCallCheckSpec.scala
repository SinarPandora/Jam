package o.lartifa.jam.common.util

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.io.File
import scala.collection.mutable.ListBuffer

/**
 * 主代码里直接调用 requests 时，必须同时写上 readTimeout 和 connectTimeout。
 * 这两个参数在 requests 里传 0（也就是不写）会一直等。
 *
 * 只扫描各模块的 src/main。注释和字符串里的同名调用不算。
 * 插值字符串内部的调用（例如 s"${requests.get(url)}"）不在检查范围内。
 */
object HttpTimeoutCallCheck {
  private val Methods = Set("get", "post", "put", "delete", "head", "patch")

  final case class Hit(file: String, line: Int, message: String) {
    override def toString: String = s"$file:$line: $message"
  }

  def scanRepo(root: File = repoRoot()): List[Hit] =
    scalaMainSources(root).flatMap { file =>
      val rel = root.toPath.relativize(file.toPath).toString.replace('\\', '/')
      find(readUtf8(file), rel)
    }

  def find(source: String, file: String): List[Hit] = {
    val chars = source.toCharArray
    val hits = ListBuffer.empty[Hit]
    var i = 0
    while (i < chars.length) {
      if (isBoundary(chars, i)) {
        val ident = readIdent(chars, i)
        val hit = callHit(chars, source, file, i, ident)
        if (hit.isDefined) {
          hits += hit.get._1
          i = math.max(hit.get._2, i + 1)
        } else i += 1
      } else {
        i = skipTrivia(chars, i)
      }
    }
    hits.toList
  }

  /** @return 违规说明，以及这次调用结束位置（闭合括号之后） */
  private def callHit(
    chars: Array[Char],
    source: String,
    file: String,
    at: Int,
    ident: String,
  ): Option[(Hit, Int)] = {
    val methodAndParen = ident match {
      case "requests" =>
        methodCall(chars, at + ident.length, Methods)
      case "session" =>
        methodCall(chars, at + ident.length, Set("get"))
      case _ =>
        None
    }
    methodAndParen.map { case (method, parenAt) =>
      val (args, end) = scanArgs(chars, parenAt)
      val hit =
        if (hasBothTimeouts(args)) None
        else Some(Hit(file, lineOf(source, at), s"$ident.$method 没有同时写 readTimeout 和 connectTimeout"))
      (hit, end)
    }.flatMap { case (hit, end) => hit.map(h => (h, end)) }
  }

  private def methodCall(chars: Array[Char], afterIdent: Int, allowed: Set[String]): Option[(String, Int)] = {
    val dotAt = skipWs(chars, afterIdent)
    if (dotAt >= chars.length || chars(dotAt) != '.') None
    else {
      val methodAt = skipWs(chars, dotAt + 1)
      val method = readIdent(chars, methodAt)
      if (!allowed.contains(method)) None
      else {
        val parenAt = skipWs(chars, methodAt + method.length)
        if (parenAt < chars.length && chars(parenAt) == '(') Some((method, parenAt)) else None
      }
    }
  }

  private def hasBothTimeouts(args: String): Boolean = {
    val read = """(?s)\breadTimeout\s*=""".r
    val connect = """(?s)\bconnectTimeout\s*=""".r
    read.findFirstIn(args).isDefined && connect.findFirstIn(args).isDefined
  }

  /** 从 `(` 扫到配对的 `)`。返回值里的参数文本已去掉注释和字符串。 */
  private def scanArgs(chars: Array[Char], openParen: Int): (String, Int) = {
    val buf = new StringBuilder
    var i = openParen + 1
    var depth = 1
    while (i < chars.length && depth > 0) {
      val c = chars(i)
      if (c == '/' && i + 1 < chars.length && chars(i + 1) == '/') {
        i = skipLineComment(chars, i)
      } else if (c == '/' && i + 1 < chars.length && chars(i + 1) == '*') {
        i = skipBlockComment(chars, i)
      } else if (c == '"') {
        i = skipString(chars, i)
        buf.append(' ')
      } else if (c == '\'') {
        i = skipChar(chars, i)
        buf.append(' ')
      } else if (c == '(') {
        depth += 1
        buf.append(c)
        i += 1
      } else if (c == ')') {
        depth -= 1
        if (depth > 0) buf.append(c)
        i += 1
      } else {
        buf.append(c)
        i += 1
      }
    }
    (buf.toString, i)
  }

  private def skipTrivia(chars: Array[Char], i: Int): Int =
    if (i >= chars.length) i
    else if (chars(i) == '/' && i + 1 < chars.length && chars(i + 1) == '/') skipLineComment(chars, i)
    else if (chars(i) == '/' && i + 1 < chars.length && chars(i + 1) == '*') skipBlockComment(chars, i)
    else if (chars(i) == '"') skipString(chars, i)
    else if (chars(i) == '\'') skipChar(chars, i)
    else i + 1

  private def isBoundary(chars: Array[Char], i: Int): Boolean =
    i < chars.length && isIdentStart(chars(i)) && (i == 0 || !isIdentPart(chars(i - 1)))

  private def isIdentStart(c: Char): Boolean = c.isLetter || c == '_' || c == '$'

  private def isIdentPart(c: Char): Boolean = c.isLetterOrDigit || c == '_' || c == '$'

  private def readIdent(chars: Array[Char], i: Int): String = {
    var j = i
    if (j < chars.length && isIdentStart(chars(j))) {
      j += 1
      while (j < chars.length && isIdentPart(chars(j))) j += 1
    }
    if (j == i) "" else new String(chars, i, j - i)
  }

  private def skipWs(chars: Array[Char], i: Int): Int = {
    var j = i
    while (j < chars.length && chars(j).isWhitespace) j += 1
    j
  }

  private def skipLineComment(chars: Array[Char], i: Int): Int = {
    var j = i
    while (j < chars.length && chars(j) != '\n') j += 1
    j
  }

  private def skipBlockComment(chars: Array[Char], i: Int): Int = {
    var j = i + 2
    while (j + 1 < chars.length && !(chars(j) == '*' && chars(j + 1) == '/')) j += 1
    math.min(chars.length, j + 2)
  }

  private def skipString(chars: Array[Char], i: Int): Int = {
    val triple = i + 2 < chars.length && chars(i + 1) == '"' && chars(i + 2) == '"'
    if (triple) {
      var j = i + 3
      while (j + 2 < chars.length && !(chars(j) == '"' && chars(j + 1) == '"' && chars(j + 2) == '"')) j += 1
      math.min(chars.length, j + 3)
    } else {
      var j = i + 1
      while (j < chars.length && chars(j) != '"' && chars(j) != '\n') {
        if (chars(j) == '\\' && j + 1 < chars.length) j += 2 else j += 1
      }
      math.min(chars.length, if (j < chars.length && chars(j) == '"') j + 1 else j)
    }
  }

  private def skipChar(chars: Array[Char], i: Int): Int = {
    var j = i + 1
    if (j < chars.length && chars(j) == '\\') j += 2 else j += 1
    if (j < chars.length && chars(j) == '\'') j + 1 else math.min(chars.length, j)
  }

  private def lineOf(source: String, idx: Int): Int = {
    var n = 1
    var k = 0
    val end = math.min(idx, source.length)
    while (k < end) {
      if (source.charAt(k) == '\n') n += 1
      k += 1
    }
    n
  }

  def repoRoot(): File = {
    val start = new File(System.getProperty("user.dir")).getAbsoluteFile
    Iterator.iterate(start)(_.getParentFile).takeWhile(_ != null).find { dir =>
      new File(dir, "build.sbt").isFile && new File(dir, "jam_self").isDirectory
    }.getOrElse(sys.error(s"从 $start 向上找不到果酱仓库根目录"))
  }

  private def scalaMainSources(root: File): List[File] = {
    val fixed = List("jam_self", "jam_utils", "one_bot_runtime").map(name => new File(root, s"$name/src/main"))
    val pluginsDir = new File(root, "plugins")
    val plugins =
      Option(pluginsDir.listFiles()).toList.flatten.filter(_.isDirectory).map(dir => new File(dir, "src/main"))
    (fixed ++ plugins).filter(_.isDirectory).flatMap(walkScala)
  }

  private def walkScala(dir: File): List[File] = {
    val children = Option(dir.listFiles()).toList.flatten
    children.filter(f => f.isFile && f.getName.endsWith(".scala")).toList ++
      children.filter(_.isDirectory).toList.flatMap(walkScala)
  }

  private def readUtf8(file: File): String = {
    val src = scala.io.Source.fromFile(file, "UTF-8")
    try src.mkString
    finally src.close()
  }
}

@RunWith(classOf[JUnitRunner])
class HttpTimeoutCallCheckSpec extends AnyFlatSpec with Matchers {

  "HttpTimeoutCallCheck" should "flag a requests.get that can wait forever" in {
    val hits = HttpTimeoutCallCheck.find("""requests.get("http://example")""", "Sample.scala")
    hits.map(_.message) should contain("requests.get 没有同时写 readTimeout 和 connectTimeout")
  }

  it should "flag a call that only sets readTimeout" in {
    val hits = HttpTimeoutCallCheck.find("requests.get(url, readTimeout = 15000)", "Sample.scala")
    hits should not be empty
  }

  it should "accept both timeouts, including across lines and nested calls" in {
    val src =
      """requests.post(
        |  url,
        |  headers = Map("A" -> "B"),
        |  readTimeout = timeoutMs,
        |  connectTimeout = math.min(timeoutMs, 10000),
        |  check = false,
        |)""".stripMargin
    HttpTimeoutCallCheck.find(src, "Sample.scala") shouldBe empty
  }

  it should "ignore the same call when it only appears in a comment or a string" in {
    val src =
      """// requests.get("http://example")
        |val note = "requests.get(\"http://example\")"
        |session.get(url, readTimeout = 1, connectTimeout = 2)
        |""".stripMargin
    HttpTimeoutCallCheck.find(src, "Sample.scala") shouldBe empty
  }

  it should "not treat a timeout written only in a comment as real" in {
    val src =
      """requests.get(
        |  url, // readTimeout = 1, connectTimeout = 1
        |)""".stripMargin
    HttpTimeoutCallCheck.find(src, "Sample.scala") should not be empty
  }

  it should "flag session.get without a connect timeout" in {
    val hits = HttpTimeoutCallCheck.find("session.get(imageURL, readTimeout = 20000)", "Sample.scala")
    hits.map(_.message) should contain("session.get 没有同时写 readTimeout 和 connectTimeout")
  }

  it should "find no untimed HTTP calls in main sources" in {
    val hits = HttpTimeoutCallCheck.scanRepo()
    withClue(hits.mkString("\n") + "\n") {
      hits shouldBe empty
    }
  }
}
