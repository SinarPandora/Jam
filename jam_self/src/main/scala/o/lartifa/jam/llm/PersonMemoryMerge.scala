package o.lartifa.jam.llm

/**
 * 人物笔记合并：把攒批片段与已有笔记（含主人手写）合成短笔记。
 * 只产出 prompt / 清洗，不调网络。
 */
object PersonMemoryMerge {

  final case class BuiltPrompt(system: String, user: String)

  val DefaultPrompt: String =
    """你在维护机器人对某人的长期印象短笔记。
      |规则：
      |- 只保留真正稳定、长期有效的信息（常用称呼、长期喜好/忌口、明确关系、正式约定）
      |- 合并旧笔记与新片段，不要丢掉主人原先写明的事实
      |- 必须忽略并逐步淘汰一次性玩梗、起外号斗嘴、临时闹别扭、随口调侃或已翻篇的小拒绝（不要写“对方曾叫我……我不喜欢/已拒绝”这种记仇句子）
      |- 去掉一次性闲聊、脏话堆砌、无信息重复
      |- 用中文短句，总分不超过 8 句
      |- 只输出笔记正文，不要标题、不要解释、不要 markdown""".stripMargin

  def buildPrompt(
    existingNote: Option[String],
    snippets: List[String],
    systemPrompt: String = DefaultPrompt,
  ): BuiltPrompt = {
    val prior = existingNote.map(_.trim).filter(_.nonEmpty).getOrElse("（暂无）")
    val body = snippets.map(_.trim).filter(_.nonEmpty).mkString("\n- ")
    val system = Option(systemPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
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
