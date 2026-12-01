package o.lartifa.jam.llm

/** 人物笔记条目类型与来源。 */
object PersonNoteKinds {
  val Address: String = "address"
  val Preference: String = "preference"
  val Impression: String = "impression"

  val SourceAuto: String = "auto"
  val SourceMaster: String = "master"

  val AllKinds: Set[String] = Set(Address, Preference, Impression)
  val AllSources: Set[String] = Set(SourceAuto, SourceMaster)

  def normalizeKind(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case Address | "称呼" | "关系"     => Address
      case Impression | "评价" | "印象" => Impression
      case _                             => Preference
    }

  def normalizeSource(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case SourceMaster | "主人" | "手动" => SourceMaster
      case _                              => SourceAuto
    }

  def kindLabel(kind: String): String =
    normalizeKind(kind) match {
      case Address    => "称呼"
      case Impression => "评价"
      case _          => "偏好"
    }

  /** 主人手写内容偏称呼时标 address，否则 preference。 */
  def guessKindForMaster(content: String): String = {
    val t = Option(content).map(_.trim).getOrElse("")
    if (t.isEmpty) Preference
    else if (
      t.contains("称呼") || t.contains("叫") || t.contains("姐姐") || t.contains("哥哥") ||
        t.contains("主人") || t.startsWith("称")
    ) Address
    else Preference
  }
}
