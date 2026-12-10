package o.lartifa.jam.sourcecheck

/** 注释遮蔽、括号配对、行号等文本帮手。 */
private[sourcecheck] object LessonScanText {
  def sliceBetween(text: String, start: String, endMarkers: List[String]): String = {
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

  def maskNonCode(source: String): String = {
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

  def skipLiteral(source: String, quoteAt: Int): Int = {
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

  def matchingBrace(source: String, open: Int): Int = {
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

  def skipChar(source: String, i: Int): Int = {
    val n = source.length
    var j = i + 1
    if (j < n && source.charAt(j) == '\\') {
      j += 1
      while (j < n && source.charAt(j) != '\'') j += 1
      if (j < n) j + 1 else n
    } else if (j + 1 < n && source.charAt(j + 1) == '\'') j + 2
    else i + 1
  }

  def readIdent(source: String, at: Int): (String, Int) = {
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

  def containsHan(ident: String): Boolean = {
    var i = 0
    while (i < ident.length) {
      val cp = ident.codePointAt(i)
      if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
      i += Character.charCount(cp)
    }
    false
  }

  def interpolatorName(source: String, quoteAt: Int): String = {
    var i = quoteAt - 1
    while (i >= 0 && isIdentChar(source.charAt(i))) i -= 1
    if (i + 1 >= quoteAt) "" else source.substring(i + 1, quoteAt)
  }

  def isInterpolator(source: String, quoteAt: Int): Boolean =
    quoteAt > 0 && isIdentChar(source.charAt(quoteAt - 1))

  def isIdentChar(c: Char): Boolean =
    c == '_' || Character.isLetter(c) || Character.isDigit(c)

  def findEq(masked: String, from: Int, until: Int): Int = {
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

  def findWord(text: String, word: String): Int = {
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

  def keywordBefore(text: String, at: Int, word: String): Boolean = {
    var i = at - 1
    while (i >= 0 && text.charAt(i).isWhitespace) i -= 1
    val start = i - word.length + 1
    if (start < 0) false
    else {
      val prevOk = start == 0 || !isIdentChar(text.charAt(start - 1))
      prevOk && text.startsWith(word, start)
    }
  }

  def rootPrefixed(text: String, at: Int): Boolean =
    at >= 7 && text.startsWith("_root_.", at - 7)

  def lineHasImport(text: String, at: Int): Boolean = {
    val lineStart = text.lastIndexOf('\n', math.max(0, at - 1)) + 1
    val lineEndNl = text.indexOf('\n', at)
    val lineEnd = if (lineEndNl < 0) text.length else lineEndNl
    text.substring(lineStart, lineEnd).contains("import ")
  }

  def blank(sb: StringBuilder, from: Int, until: Int): Unit = {
    var i = from
    val end = math.min(until, sb.length)
    while (i < end) {
      if (sb.charAt(i) != '\n') sb.setCharAt(i, ' ')
      i += 1
    }
  }

  def boundedIndex(source: String, target: String, from: Int, until: Int): Int = {
    val j = source.indexOf(target, from)
    if (j < 0 || j >= until) -1 else j
  }

  def lineOf(source: String, index: Int): Int = {
    var n = 1
    var i = 0
    val stop = math.min(math.max(index, 0), source.length)
    while (i < stop) {
      if (source.charAt(i) == '\n') n += 1
      i += 1
    }
    n
  }

  val Colored = """(?<![A-Za-z0-9_])ConsoleColoredEnv(?![A-Za-z0-9_])""".r
  val FromUrl = """(?<![A-Za-z0-9_])TransactorZIO\.fromUrl(?![A-Za-z0-9_])""".r
  val Tupled = """(?<!apply)\.tupled\b""".r
  val GivenWord = """\bgiven\b""".r
  val EnumDef = """(?m)^[ \t]*enum\b""".r
  val SqlStar = """import\s+zio\.blocks\.sql\.(?:\*|_)""".r
  val ZioUpper = """(?<![A-Za-z0-9_])zio\.([A-Z][A-Za-z0-9_]*)""".r
  val ImportZio = """(?m)^[ \t]*import\s+zio\b""".r
  val SchemaDerived = """(?<![A-Za-z0-9_])Schema\.derived\b""".r
  val DefStart = """(?m)^[ \t]*(?:(?:private|protected|override|final|implicit|inline|abstract)[ \t]+)*def\b""".r
  val NoneWord = """(?<![A-Za-z0-9_.])None(?![A-Za-z0-9_])""".r
  val H2Url = """(?i)jdbc:h2:""".r
  val VariablesSql = """(?i)\b(?:create\s+table|update|insert\s+into|into|from|join)\s+variables\b""".r
}
