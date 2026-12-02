package o.lartifa.jam.llm

/**
 * 人物笔记合并：把攒批片段与已有条目合成结构化事实行。
 * 只产出 prompt / 解析，不调网络。
 */
object PersonMemoryMerge {

  final case class BuiltPrompt(system: String, user: String)

  final case class DraftFact(kind: String, content: String, source: String = PersonNoteKinds.SourceAuto)

  val DefaultPrompt: String =
    """你在维护机器人对某人的长期印象条目（结构化）。
      |规则：
      |- 只保留真正稳定、长期有效的信息
      |- 每条一行，格式必须是：kind|内容
      |- kind 只能是 address（称呼/关系）、preference（喜好/忌口/约定）、impression（主观评价）
      |- 合并旧条目与新片段；标了 master 的旧条目不要丢掉，除非对方明确要求忘掉
      |- 只写「这个人自己」：怎么称呼他、他的喜好忌口、你对他的印象
      |- 禁止写入关于机器人主人/管理员、或「谁是你的主人」这类全局主从；那不是这个人的印象
      |- 禁止把第三人的事记成这个人的条目（例如别人提到花匠/主人时，不要写成对方常称呼我的主人）
      |- 与旧条目意思相同或只是截断/扩写时，改写旧条，禁止再输出一条近似重复
      |- 必须忽略一次性玩梗、临时闹别扭、测试角色口吻（如「海马体冒烟」）、已翻篇的闲聊
      |- 对方说忘掉 / 测试数据 / 别再提时，不要再输出对应内容
      |- 总分不超过 8 条；只输出条目行，不要标题、解释、markdown""".stripMargin

  /**
   * 自动识人不应挂到「当前说话人」名下的全局主从 / Bot 侧身份句。
   * 主人手写（source=master）不在此拦截。
   */
  def isBotGlobalMisattribution(content: String): Boolean = {
    val t = Option(content).map(_.trim).getOrElse("")
    if (t.isEmpty) false
    else {
      val hits =
        t.contains("我的主人") ||
          t.contains("你的主人") ||
          t.contains("称呼我的主人") ||
          t.contains("你的管理") ||
          t.contains("我的管理") ||
          t.contains("是你的主人") ||
          t.contains("是你的管理") ||
          t.contains("机器人的主人")
      hits || (t.contains("主人") && t.contains("管理") && (t.contains("称呼") || t.contains("约定") || t.contains("固定")))
    }
  }

  def dropBotGlobalAutoFacts(facts: List[DraftFact]): List[DraftFact] =
    facts.filterNot { f =>
      PersonNoteKinds.normalizeSource(f.source) == PersonNoteKinds.SourceAuto &&
      isBotGlobalMisattribution(f.content)
    }

  def buildPrompt(
    existingLines: List[String],
    snippets: List[String],
    suppressNeedles: List[String] = Nil,
    systemPrompt: String = DefaultPrompt,
  ): BuiltPrompt = {
    val prior =
      if (existingLines.isEmpty) "（暂无）"
      else existingLines.map(_.trim).filter(_.nonEmpty).mkString("\n")
    val body = snippets.map(_.trim).filter(_.nonEmpty).mkString("\n- ")
    val banned =
      if (suppressNeedles.isEmpty) "（无）"
      else suppressNeedles.map(_.trim).filter(_.nonEmpty).mkString("、")
    val system = Option(systemPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val user =
      s"""旧条目（可能含 source=master）：
         |$prior
         |
         |禁止再写入的关键词：
         |$banned
         |
         |新近片段：
         |- $body
         |
         |请输出合并后的条目（每行 kind|内容）：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  /** 兼容旧调用：整本笔记当 preference 行。 */
  def buildPromptFromBlob(
    existingNote: Option[String],
    snippets: List[String],
    systemPrompt: String = DefaultPrompt,
  ): BuiltPrompt = {
    val lines =
      existingNote
        .map(_.trim)
        .filter(_.nonEmpty)
        .toList
        .flatMap(_.linesIterator.map(_.trim).filter(_.nonEmpty))
        .map(c => s"${PersonNoteKinds.Preference}|$c")
    buildPrompt(lines, snippets, Nil, systemPrompt)
  }

  def formatExistingFact(kind: String, content: String, source: String): String = {
    val k = PersonNoteKinds.normalizeKind(kind)
    val c = Option(content).map(_.trim).getOrElse("")
    val src = PersonNoteKinds.normalizeSource(source)
    if (src == PersonNoteKinds.SourceMaster) s"$k|master|$c" else s"$k|$c"
  }

  def parseFacts(raw: String, maxItems: Int = 8): List[DraftFact] =
    dropBotGlobalAutoFacts(
      Option(raw)
        .getOrElse("")
        .linesIterator
        .map(_.trim)
        .filter(_.nonEmpty)
        .filterNot(l => l.startsWith("```") || l.startsWith("#"))
        .flatMap(parseLine)
        .foldLeft(List.empty[DraftFact]) { (acc, fact) =>
          if (acc.size >= maxItems) acc
          else if (acc.exists(_.content == fact.content)) acc
          else acc :+ fact
        },
    )

  private def parseLine(line: String): Option[DraftFact] = {
    val cleaned = line.replaceFirst(raw"^[-*•]\s*", "").trim
    cleaned.split("\\|", 3).toList.map(_.trim).filter(_.nonEmpty) match {
      case kind :: "master" :: content :: Nil if content.nonEmpty =>
        Some(DraftFact(PersonNoteKinds.normalizeKind(kind), content.take(200), PersonNoteKinds.SourceMaster))
      case kind :: content :: Nil if content.nonEmpty && !content.equalsIgnoreCase("master") =>
        Some(DraftFact(PersonNoteKinds.normalizeKind(kind), content.take(200), PersonNoteKinds.SourceAuto))
      case kind :: content :: Nil if PersonNoteKinds.AllKinds.contains(PersonNoteKinds.normalizeKind(kind)) =>
        None
      case single :: Nil if single.nonEmpty =>
        // 模型偶发不按格式：整行当 preference
        Some(DraftFact(PersonNoteKinds.Preference, single.take(200), PersonNoteKinds.SourceAuto))
      case _ => None
    }
  }

  /** 旧整本笔记懒迁移：按行切成 preference。 */
  def splitBlobToDrafts(blob: String): List[DraftFact] =
    Option(blob)
      .getOrElse("")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(l => l.startsWith("```") || l.startsWith("#") || l == "（暂无）" || l.startsWith("暂无"))
      .take(8)
      .map(c => DraftFact(PersonNoteKinds.Preference, c.take(200), PersonNoteKinds.SourceAuto))
      .toList

  def formatForPrompt(facts: List[(String, String)]): String =
    facts
      .map { case (kind, content) =>
        val c = content.trim
        if (c.isEmpty) ""
        else s"- [${PersonNoteKinds.kindLabel(kind)}] $c"
      }
      .filter(_.nonEmpty)
      .mkString("\n")

  /** @deprecated 旧整本清洗仍给测试用 */
  def sanitizeNote(raw: String, maxChars: Int = 2000): String =
    parseFacts(raw)
      .map(_.content)
      .mkString("\n")
      .take(math.max(1, maxChars))
      .trim
}
