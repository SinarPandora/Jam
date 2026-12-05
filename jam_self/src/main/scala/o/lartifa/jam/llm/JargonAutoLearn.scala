package o.lartifa.jam.llm

/**
 * 最小黑话自学习：从一句短定义里抽出「词 → 释义」。
 * 只认单行、短词，避免误学长句。
 */
object JargonAutoLearn {

  private val CqPattern = """\[CQ:[^\]]*\]""".r

  private val Pattern =
    """^\s*(.{1,20}?)\s*(?:就是|是指|＝|=)\s*(.{1,40}?)\s*$""".r

  final case class Learned(term: String, meaning: String)

  private val ForbiddenTermChars = Set('[', ']', '：', ':', '，', ',', '。', '！', '!', '？', '?', '；', ';', '"', '“', '”', '「', '」')

  def extract(text: String): Option[Learned] = {
    val clean = CqPattern.replaceAllIn(Option(text).getOrElse(""), " ").replaceAll("""\s+""", " ").trim
    if (clean.isEmpty || clean.contains('\n') || clean.length > 80) None
    else
      clean match {
        case Pattern(term, meaning) =>
          val t = term.trim
          val m = meaning.trim
          if (t.isEmpty || m.isEmpty || t == m || t.exists(ForbiddenTermChars.contains)) None
          else Some(Learned(t, m))
        case _ => None
      }
  }
}
