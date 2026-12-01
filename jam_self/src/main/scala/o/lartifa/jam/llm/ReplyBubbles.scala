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
