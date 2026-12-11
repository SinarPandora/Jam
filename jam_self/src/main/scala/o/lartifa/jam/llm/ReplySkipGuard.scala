package o.lartifa.jam.llm

/**
 * 群聊非点名主动插话的生成侧闭嘴守卫：
 * 当模型结合完整上下文意识到对方其实在定向问某位群友要信息或办事、不需要机器人搭腔时，
 * 允许输出 `[SKIP]`（单线或多线中的某条），发送前识别并丢弃，避免硬接甩锅。
 */
object ReplySkipGuard {

  val SkipToken: String = "[SKIP]"

  val SingleLineSkipHint: String =
    s"如果结合上下文判断对方其实是在定向找某位具体群友问话、要信息或办事，并不是在问你、也不需要你插嘴，请只输出 $SkipToken（不要解释，也不要多写别的字）；如果是公开闲聊吐槽，照常自然接话。"

  def multiLineSkipHint(skippableIds: List[String]): String = {
    val ids = skippableIds.map(_.trim.toUpperCase).filter(_.nonEmpty).distinct
    if (ids.isEmpty) ""
    else if (ids.sizeIs == 1) {
      val id = ids.head
      s"如果 [$id] 结合上下文判断是在定向找某位具体群友问话、要信息或办事、并不需要你插嘴，该条只写「[$id] $SkipToken」即可；公开闲聊吐槽照常接。"
    } else
      s"如果某条线（${ids.map(id => s"[$id]").mkString("、")}）结合上下文判断是在定向找某位具体群友问话、要信息或办事、并不需要你插嘴，那条只写「[L编号] $SkipToken」即可；公开闲聊吐槽照常接。"
  }

  private val LeadingLineTagRegex = """(?i)^\s*\[?L\d+\]?\s*[:：]?\s*(.+)$""".r
  private val BracketSkipPrefixRegex = """(?i)^[\[\【]\s*skip\s*[\]\】](?:\s*(?:[:：\-—]|[\(（][^\)）]*[\)）]|不回|跳过|不接)\s*.*)?$""".r
  private val BareSkipRegex = """(?i)^[\s"'`“”‘’\[\【\(（]*skip[\s"'`“”‘’\]\】\)）。，,！!？?~～…]*$""".r

  /**
   * 判定生成结果（或其单条线内容）是否为主动跳过标记。
   * 正常人话里夹带英文 skip（例如「这关直接 skip 吧」）返回 false，不会误吞。
   */
  def isSkipResponse(raw: String): Boolean = {
    val noThink = ReplyBubbles.stripThinking(raw).trim
    if (noThink.isEmpty) false
    else {
      val singleLine = noThink.linesIterator.map(_.trim).filter(_.nonEmpty).mkString(" ")
      val body = singleLine match {
        case LeadingLineTagRegex(rest) => rest.trim
        case other                     => other
      }
      BareSkipRegex.pattern.matcher(body).matches() ||
      BracketSkipPrefixRegex.pattern.matcher(body).matches()
    }
  }
}
