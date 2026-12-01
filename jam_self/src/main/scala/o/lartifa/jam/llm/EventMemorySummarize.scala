package o.lartifa.jam.llm

/**
 * 会话事件摘要：把攒批片段压成一条可检索短摘要（无网络）。
 */
object EventMemorySummarize {

  final case class BuiltPrompt(system: String, user: String)

  val DefaultPrompt: String =
    """你在给群聊/私聊写一条事件短摘要，供以后回想。
      |规则：
      |- 1～3 句中文，说清发生了什么、和谁、有无约定
      |- 侧重群聊整体发生的事或有后续意义的约定，不要把随口斗嘴记成长期矛盾
      |- 不要逐句复读，不要 markdown，不要列表符号以外的装饰
      |- 只输出摘要正文""".stripMargin

  def buildPrompt(snippets: List[String], systemPrompt: String = DefaultPrompt): BuiltPrompt = {
    val body = snippets.map(_.trim).filter(_.nonEmpty).mkString("\n- ")
    val system = Option(systemPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val user =
      s"""最近片段：
         |- $body
         |
         |请输出一条短摘要：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  def sanitizeSummary(raw: String, maxChars: Int = 500): String =
    raw
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(l => l.startsWith("```") || l.startsWith("#"))
      .mkString(" ")
      .take(math.max(1, maxChars))
      .trim
}
