package o.lartifa.jam.llm

/**
 * 认真思考的长回复：按句切开，1～2 句一条消息。
 */
object ReplyBubbles {
  val LongSentenceChars: Int = 40

  /** 剥掉思考标记后再分句打包。剥完为空则返回空列表。 */
  def bubbles(raw: String): List[String] = {
    val cleaned = stripThinking(raw)
    if (cleaned.isEmpty) Nil
    else pack(splitSentences(cleaned))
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

  def pack(sentences: List[String]): List[String] = {
    if (sentences.isEmpty) Nil
    else {
      val out = scala.collection.mutable.ListBuffer.empty[String]
      var i = 0
      while (i < sentences.length) {
        val first = sentences(i)
        if (first.length > LongSentenceChars || i + 1 >= sentences.length) {
          out += first
          i += 1
        } else {
          out += s"$first${sentences(i + 1)}"
          i += 2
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
