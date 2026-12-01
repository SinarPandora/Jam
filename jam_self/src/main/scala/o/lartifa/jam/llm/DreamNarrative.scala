package o.lartifa.jam.llm

/**
 * 梦境文案：把夜间整理日志压成第一人称短梦（无网络）。
 */
object DreamNarrative {

  final case class BuiltPrompt(system: String, user: String)

  val DefaultPrompt: String =
    """你是机器人，刚睡下正在做梦。
      |根据今晚整理到的记忆片段，写一段第一人称短梦。
      |规则：
      |- 2～5 句中文，口语、温柔一点
      |- 可以跳跃、朦胧，但别编造恐怖内容
      |- 不要 markdown，不要对主人说话，不要提「摘要」「整理」
      |- 只输出梦的正文""".stripMargin

  def buildPrompt(
    maintenanceLines: List[String],
    systemPrompt: String = DefaultPrompt,
  ): BuiltPrompt = {
    val body =
      maintenanceLines.map(_.trim).filter(_.nonEmpty).mkString("\n- ")
    val system = Option(systemPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val user =
      s"""今晚整理到：
         |- $body
         |
         |请写出梦境：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  def sanitizeDream(raw: String, maxChars: Int = 400): String =
    raw
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(l => l.startsWith("```") || l.startsWith("#"))
      .mkString("\n")
      .take(math.max(1, maxChars))
      .trim
}
