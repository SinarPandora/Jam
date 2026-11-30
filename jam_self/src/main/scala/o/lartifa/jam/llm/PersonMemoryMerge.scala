package o.lartifa.jam.llm

/**
 * 人物笔记合并：把攒批片段与已有笔记（含主人手写）合成短笔记。
 * 只产出 prompt / 清洗，不调网络。
 */
object PersonMemoryMerge {

  final case class BuiltPrompt(system: String, user: String)

  def buildPrompt(existingNote: Option[String], snippets: List[String]): BuiltPrompt = {
    val prior = existingNote.map(_.trim).filter(_.nonEmpty).getOrElse("（暂无）")
    val body = snippets.map(_.trim).filter(_.nonEmpty).mkString("\n- ")
    val system =
      """你在维护机器人对某人的短笔记。
        |规则：
        |- 只保留稳定、可复用的人物信息（称呼、偏好、关系、约定）
        |- 合并旧笔记与新片段，不要丢掉主人原先写明的事实
        |- 去掉一次性闲聊、脏话堆砌、无信息重复
        |- 用中文短句，总分不超过 8 句
        |- 只输出笔记正文，不要标题、不要解释、不要 markdown""".stripMargin
    val user =
      s"""旧笔记：
         |$prior
         |
         |新近片段：
         |- $body
         |
         |请输出合并后的笔记：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  def sanitizeNote(raw: String, maxChars: Int = 2000): String =
    raw
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(l => l.startsWith("```") || l.startsWith("#"))
      .mkString("\n")
      .take(math.max(1, maxChars))
      .trim
}
