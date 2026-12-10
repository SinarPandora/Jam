package o.lartifa.jam.sourcecheck

import scala.collection.mutable.ListBuffer

/** 跳过注释与字面量，并扫插值里的旧写法。 */
private[sourcecheck] object LessonScanWalk {
  def walk(
    path: String,
    source: String,
    from: Int,
    until: Int,
    out: ListBuffer[LessonScan.Finding],
  ): Unit = {
    var i = from
    val n = math.min(until, source.length)
    while (i < n) {
      if (source.startsWith("//", i)) {
        val nl = LessonScanText.boundedIndex(source, "\n", i, n)
        i = if (nl < 0) n else nl + 1
      } else if (source.startsWith("/*", i)) {
        val end = LessonScanText.boundedIndex(source, "*/", i + 2, n)
        i = if (end < 0) n else end + 2
      } else if (source.charAt(i) == '"') {
        if (LessonScanText.isInterpolator(source, i)) i = scanInterpolator(path, source, i, out)
        else i = LessonScanText.skipLiteral(source, i)
      } else if (source.charAt(i) == '\'') {
        i = LessonScanText.skipChar(source, i)
      } else i += 1
    }
  }

  def scanInterpolator(path: String, source: String, quoteAt: Int, out: ListBuffer[LessonScan.Finding]): Int = {
    val name = LessonScanText.interpolatorName(source, quoteAt)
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
          val close = LessonScanText.matchingBrace(source, i + 1)
          walk(path, source, i + 2, math.max(i + 2, close - 1), out)
          i = close
        } else {
          val (ident, next) = LessonScanText.readIdent(source, i + 1)
          if (ident.nonEmpty && LessonScanText.containsHan(ident)) out += hanIdent(path, source, i, ident)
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

  def hanIdent(path: String, source: String, at: Int, ident: String): LessonScan.Finding = {
    val ascii = ident.takeWhile(c => c <= '~' && (c.isLetter || c.isDigit || c == '_'))
    val suggest =
      if (ascii.nonEmpty) "${" + ascii + "}" + ident.drop(ascii.length)
      else "${变量名}" + ident
    LessonScan.Finding(
      path,
      LessonScanText.lineOf(source, at),
      "interp-cjk",
      "字符串插值写成了 $" + ident + "，汉字被收进变量名。应写成 " + suggest,
    )
  }

  def quotedIdent(path: String, source: String, at: Int): LessonScan.Finding =
    LessonScan.Finding(
      path,
      LessonScanText.lineOf(source, at),
      "h2-quoted-ident",
      "sql 插值里给 type 或 value 加了引号。三重引号会变成两个引号，H2 语法直接坏掉。列名不要加引号，和 Flyway 一样。",
    )
}
