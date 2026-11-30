package o.lartifa.jam.llm

/**
 * 最小黑话自学习：从一句短定义里抽出「词 → 释义」。
 * 只认单行、短词，避免误学长句。
 */
object JargonAutoLearn {

  private val Pattern =
    """^\s*(.{1,20}?)\s*(?:就是|是指|＝|=)\s*(.{1,40}?)\s*$""".r

  final case class Learned(term: String, meaning: String)

  def extract(text: String): Option[Learned] = {
    val line = Option(text).map(_.trim).getOrElse("")
    if (line.isEmpty || line.contains('\n') || line.length > 80) None
    else
      line match {
        case Pattern(term, meaning) =>
          val t = term.trim
          val m = meaning.trim
          if (t.isEmpty || m.isEmpty || t == m) None
          else Some(Learned(t, m))
        case _ => None
      }
  }
}
