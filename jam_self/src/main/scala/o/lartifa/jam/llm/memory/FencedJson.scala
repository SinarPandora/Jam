package o.lartifa.jam.llm.memory

/**
 * 模型用 ``` 围栏包住 JSON 对象时，剥掉围栏，并取出最外层 `{...}`。
 *
 * 话题卡、网感抽取的剥法不同（要的是数组，围栏规则也不一样），不要并进来。
 */
object FencedJson {

  def stripFence(raw: String): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.startsWith("```")) {
      t.linesIterator
        .dropWhile(l => l.trim.startsWith("```"))
        .takeWhile(l => !l.trim.startsWith("```"))
        .mkString("\n")
        .trim
    } else t
  }

  def extractObject(raw: String): Option[String] = {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start >= 0 && end > start) Some(raw.substring(start, end + 1))
    else None
  }
}
