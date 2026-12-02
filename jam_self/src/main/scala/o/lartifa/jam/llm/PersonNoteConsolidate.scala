package o.lartifa.jam.llm

/**
 * 夜间整理人物笔记：无新聊天，只把意思重复/改写的旧条合并成更少条目。
 * 只产出 prompt；解析复用 PersonMemoryMerge.parseFacts。
 */
object PersonNoteConsolidate {

  final case class BuiltPrompt(system: String, user: String)

  val DefaultPrompt: String =
    """你在整理机器人对某人的长期印象条目。
      |规则：
      |- 没有新聊天；只整理旧条目，禁止发明新事实
      |- 意思相同、截断/扩写、同题材改写（例如同一游戏/作品换种说法）必须合并成一条，保留信息更完整的写法
      |- 对立信息（喜欢 vs 讨厌）不要合并，分开保留
      |- 每条一行，格式必须是：kind|内容；master 旧条写成 kind|master|内容，且不得丢掉
      |- kind 只能是 address、preference、impression
      |- 只输出条目行，不要标题、解释、markdown；条数不设上限，该留的都留""".stripMargin

  def buildPrompt(
    existingLines: List[String],
    systemPrompt: String = DefaultPrompt,
  ): BuiltPrompt = {
    val prior =
      if (existingLines.isEmpty) "（暂无）"
      else existingLines.map(_.trim).filter(_.nonEmpty).mkString("\n")
    val system = Option(systemPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val user =
      s"""旧条目（可能含 source=master）：
         |$prior
         |
         |请输出整理后的条目（每行 kind|内容；重复项合并）：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  /** 正文集合是否实质相同（忽略顺序与近义折叠后的条数）。 */
  def sameFactSet(
    before: List[PersonNoteLifecycle.FactView],
    after: List[PersonMemoryMerge.DraftFact],
  ): Boolean = {
    if (before.size != after.size) false
    else {
      val left = before.map(f => PersonNoteKinds.normalizeKind(f.kind) -> PersonNoteLifecycle.normalizeContentForDedupe(f.content)).toSet
      val right = after.map(f => PersonNoteKinds.normalizeKind(f.kind) -> PersonNoteLifecycle.normalizeContentForDedupe(f.content)).toSet
      left == right
    }
  }
}
