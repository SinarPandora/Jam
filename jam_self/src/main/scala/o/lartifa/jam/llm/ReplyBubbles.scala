package o.lartifa.jam.llm

/**
 * 认真思考的长回复：按句切开，2～3 句一条消息；并提供按句边界的字符数控制。
 */
object ReplyBubbles {
  val LongSentenceChars: Int = 40
  val MaxSentencesPerBubble: Int = 3
  val MaxBubbleChars: Int = 140
  val DefaultMaxTotalChars: Int = 800

  /** 剥掉思考标记后按 2～3 句分气泡打包（不设总字数截断）。剥完为空则返回空列表。 */
  def bubbles(raw: String): List[String] = {
    val cleaned = stripThinking(raw)
    if (cleaned.isEmpty) Nil
    else pack(splitSentences(cleaned))
  }

  /** 普通闲聊（非认真思考）允许剥除的句末标点（保留右括号、右引号、CQ 码 `]` 等闭合符号）。 */
  private val TrailingPunctChars: Set[Char] = Set(
    '。', '.', '，', ',', '、', '；', ';', '：', ':', '？', '?', '！', '!', '…', '～', '~', '—',
  )

  /**
   * 去掉普通闲聊单条消息结尾的标点符号（例如 `。！？，；…～`）。
   * 若整条消息全是标点导致剥完为空，保留原文避免丢消息。
   */
  def stripTrailingPunctuation(raw: String): String = {
    val src = Option(raw).getOrElse("").trim
    if (src.isEmpty) ""
    else {
      var end = src.length
      while (end > 0 && (TrailingPunctChars.contains(src.charAt(end - 1)) || src.charAt(end - 1).isWhitespace)) {
        end -= 1
      }
      if (end <= 0) src else src.substring(0, end)
    }
  }

  /**
   * 闲聊按分割标点切成最多两句话发送（括号、引号、书名号、CQ 码等成对符号内部除外）。
   * 找不到合适切点时返回单元素列表。
   */
  def splitInTwo(raw: String): List[String] = {
    val src = Option(raw).getOrElse("").trim
    if (src.isEmpty) Nil
    else {
      val protectedMask = computeProtectedMask(src)
      val candidates = collectSplitPoints(src, protectedMask)
      if (candidates.isEmpty) List(src)
      else {
        val mid = src.length / 2.0
        val usable = candidates.flatMap { sp =>
          val left = buildLeft(src, sp)
          val right = src.substring(sp.nextStart).trim
          if (left.nonEmpty && right.nonEmpty) Some((sp, left, right))
          else None
        }
        if (usable.isEmpty) List(src)
        else {
          val balanced = usable.filter { case (_, l, r) => l.length >= 2 && r.length >= 2 }
          val pool = if (balanced.nonEmpty) balanced else usable
          // 优先句末强标点，其次离中点最近的切点
          val strongPool = pool.filter(_._1.strong)
          val pickFrom = if (strongPool.nonEmpty) strongPool else pool
          val (_, left, right) = pickFrom.minBy { case (sp, _, _) =>
            math.abs(sp.nextStart - mid)
          }
          List(left, right)
        }
      }
    }
  }

  private final case class SplitPoint(
    cutEndExclusive: Int,
    nextStart: Int,
    dropTrailingPunct: Boolean,
    strong: Boolean,
  )

  private def buildLeft(src: String, sp: SplitPoint): String = {
    val rawLeft = src.substring(0, sp.cutEndExclusive).trim
    if (sp.dropTrailingPunct) rawLeft.stripSuffix(",").stripSuffix("，").stripSuffix("、").trim
    else rawLeft
  }

  /** 标记成对符号（括号、引号、书名号、方括号等）内部索引为受保护，不在内部切分。 */
  private def computeProtectedMask(s: String): Array[Boolean] = {
    val mask = new Array[Boolean](s.length)
    val pairs = Map(
      '(' -> ')',
      '（' -> '）',
      '[' -> ']',
      '【' -> '】',
      '{' -> '}',
      '《' -> '》',
      '「' -> '」',
      '『' -> '』',
      '“' -> '”',
      '‘' -> '’',
    )
    val symmetricQuotes = Set('"', '\'')
    val stack = scala.collection.mutable.ArrayBuffer.empty[(Char, Int)]

    var i = 0
    while (i < s.length) {
      val ch = s.charAt(i)
      if (symmetricQuotes.contains(ch)) {
        stack.lastIndexWhere(_._1 == ch) match {
          case idx if idx >= 0 =>
            val (_, openIdx) = stack.remove(idx)
            stack.trimEnd(stack.length - idx)
            var k = openIdx
            while (k <= i) {
              mask(k) = true
              k += 1
            }
          case _ =>
            stack += (ch -> i)
        }
      } else if (pairs.contains(ch)) {
        stack += (pairs(ch) -> i)
      } else {
        val closeIdx = stack.lastIndexWhere(_._1 == ch)
        if (closeIdx >= 0) {
          val (_, openIdx) = stack.remove(closeIdx)
          stack.trimEnd(stack.length - closeIdx)
          var k = openIdx
          while (k <= i) {
            mask(k) = true
            k += 1
          }
        }
      }
      i += 1
    }
    mask
  }

  private def collectSplitPoints(s: String, mask: Array[Boolean]): List[SplitPoint] = {
    val out = scala.collection.mutable.ListBuffer.empty[SplitPoint]
    var i = 0
    while (i < s.length) {
      if (mask(i)) {
        i += 1
      } else {
        val ch = s.charAt(i)
        if (ch == '\n') {
          var j = i + 1
          while (j < s.length && s.charAt(j) == '\n') j += 1
          out += SplitPoint(cutEndExclusive = i, nextStart = j, dropTrailingPunct = true, strong = true)
          i = j
        } else if (ch == '…' || (ch == '.' && i + 1 < s.length && s.charAt(i + 1) == '.')) {
          var j = i
          if (ch == '…') {
            while (j < s.length && s.charAt(j) == '…') j += 1
          } else {
            while (j < s.length && s.charAt(j) == '.') j += 1
          }
          out += SplitPoint(cutEndExclusive = j, nextStart = j, dropTrailingPunct = false, strong = true)
          i = j
        } else if ("。！？!?；;".indexOf(ch) >= 0) {
          var j = i + 1
          while (j < s.length && "。！？!?；;".indexOf(s.charAt(j)) >= 0) j += 1
          out += SplitPoint(cutEndExclusive = j, nextStart = j, dropTrailingPunct = false, strong = true)
          i = j
        } else if (ch == '~' || ch == '～') {
          var j = i + 1
          while (j < s.length && (s.charAt(j) == '~' || s.charAt(j) == '～')) j += 1
          out += SplitPoint(cutEndExclusive = j, nextStart = j, dropTrailingPunct = false, strong = false)
          i = j
        } else if (ch == '.') {
          val prevDigit = i > 0 && Character.isDigit(s.charAt(i - 1))
          val nextDigit = i + 1 < s.length && Character.isDigit(s.charAt(i + 1))
          if (!prevDigit || !nextDigit) {
            out += SplitPoint(cutEndExclusive = i + 1, nextStart = i + 1, dropTrailingPunct = false, strong = true)
          }
          i += 1
        } else if (ch == '—' && i + 1 < s.length && s.charAt(i + 1) == '—') {
          var j = i
          while (j < s.length && s.charAt(j) == '—') j += 1
          out += SplitPoint(cutEndExclusive = j, nextStart = j, dropTrailingPunct = false, strong = false)
          i = j
        } else if ("，,、".indexOf(ch) >= 0) {
          val prevDigit = i > 0 && Character.isDigit(s.charAt(i - 1))
          val nextDigit = i + 1 < s.length && Character.isDigit(s.charAt(i + 1))
          if (ch == ',' && prevDigit && nextDigit) {
            i += 1
          } else {
            out += SplitPoint(cutEndExclusive = i, nextStart = i + 1, dropTrailingPunct = true, strong = false)
            i += 1
          }
        } else {
          i += 1
        }
      }
    }
    out.toList
  }

  /**
   * 字符数超限时尽量在句末标点或停顿处收口，避免硬劈半个词。
   */
  def clipAtSentence(raw: String, maxChars: Int): String = {
    val src = Option(raw).getOrElse("").trim
    if (maxChars <= 0 || src.length <= maxChars) src
    else {
      val head = src.substring(0, maxChars)
      val sentenceEnd = findLastIndex(head)(c => "。！？!?；…\n".indexOf(c) >= 0)
      if (sentenceEnd >= 0 && sentenceEnd + 1 >= math.max(1, maxChars / 3)) {
        head.substring(0, sentenceEnd + 1).trim
      } else {
        val clauseEnd = findLastIndex(head)(c => "，,、 ".indexOf(c) >= 0)
        if (clauseEnd >= math.max(1, maxChars / 2)) head.substring(0, clauseEnd).trim
        else head.trim
      }
    }
  }

  private def findLastIndex(s: String)(pred: Char => Boolean): Int = {
    var i = s.length - 1
    while (i >= 0) {
      if (pred(s.charAt(i))) return i
      i -= 1
    }
    -1
  }

  /**
   * 去掉推理字段泄漏进正文的标记：
   * 成对 / 未闭合的 `<think>…</think>`，以及单独一行的「思考：」「推理：」。
   */
  def stripThinking(raw: String): String = {
    val noTags =
      Option(raw)
        .getOrElse("")
        .replaceAll("(?is)<think\\b[^>]*>.*?</think\\s*>", "")
        .replaceAll("(?is)<think\\b[^>]*>.*$", "")
    noTags
      .linesIterator
      .map(_.trim)
      .filterNot { line =>
        val lower = line.toLowerCase
        lower.startsWith("思考：") ||
        lower.startsWith("思考:") ||
        lower.startsWith("推理：") ||
        lower.startsWith("推理:") ||
        lower.startsWith("reasoning:") ||
        lower.startsWith("thinking:")
      }
      .mkString("\n")
      .trim
  }

  def splitSentences(text: String): List[String] = {
    val src = Option(text).getOrElse("").trim
    if (src.isEmpty) Nil
    else {
      val buf = new StringBuilder
      val out = scala.collection.mutable.ListBuffer.empty[String]
      var i = 0
      while (i < src.length) {
        val ch = src.charAt(i)
        if (ch == '\n') {
          flush(buf, out)
          i += 1
        } else if (ch == '…' || (ch == '.' && i + 1 < src.length && src.charAt(i + 1) == '.')) {
          // …… 或 ...
          if (ch == '…') {
            buf.append('…')
            i += 1
            if (i < src.length && src.charAt(i) == '…') {
              buf.append('…')
              i += 1
            }
          } else {
            while (i < src.length && src.charAt(i) == '.') {
              buf.append('.')
              i += 1
            }
          }
          flush(buf, out)
        } else if ("。！？!?；".indexOf(ch) >= 0) {
          buf.append(ch)
          i += 1
          flush(buf, out)
        } else if (ch == '.') {
          val nextOk =
            i + 1 >= src.length ||
              Character.isWhitespace(src.charAt(i + 1)) ||
              "。！？!?；\n".indexOf(src.charAt(i + 1)) >= 0
          buf.append(ch)
          i += 1
          if (nextOk) flush(buf, out)
        } else {
          buf.append(ch)
          i += 1
        }
      }
      flush(buf, out)
      out.toList
    }
  }

  /** 将短句按 2～3 句打成一条气泡；单句本身过长则单独发一条。 */
  def pack(sentences: List[String]): List[String] = {
    if (sentences.isEmpty) Nil
    else {
      val out = scala.collection.mutable.ListBuffer.empty[String]
      var i = 0
      while (i < sentences.length) {
        val first = sentences(i)
        if (first.length > LongSentenceChars) {
          out += first
          i += 1
        } else {
          val buf = new StringBuilder(first)
          var count = 1
          i += 1
          while (
            i < sentences.length &&
            count < MaxSentencesPerBubble &&
            sentences(i).length <= LongSentenceChars &&
            buf.length + sentences(i).length <= MaxBubbleChars
          ) {
            buf.append(sentences(i))
            count += 1
            i += 1
          }
          out += buf.toString
        }
      }
      out.toList
    }
  }

  private def flush(buf: StringBuilder, out: scala.collection.mutable.ListBuffer[String]): Unit = {
    val t = buf.toString.trim
    buf.clear()
    if (t.nonEmpty) out += t
  }
}
