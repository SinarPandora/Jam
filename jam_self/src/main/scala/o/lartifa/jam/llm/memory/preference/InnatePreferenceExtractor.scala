package o.lartifa.jam.llm.memory.preference

/**
 * 从「2. 详细设定.txt」解析先天喜好底盘。
 * 只认「喜欢的…：」「讨厌的…：」等条目；过滤泛指人称词。
 */
object InnatePreferenceExtractor {

  final case class InnateDraft(
    topic: String,
    valence: Int,
    engagement: Int,
    reason: String,
    keywords: List[String],
  ) {
    def topicKey: String = PreferenceTopicKey.of(topic)
  }

  private val LikePrefix =
    """^(喜欢的(?:食物|人|事|东西|饮料|歌|游戏|活动)?)\s*[:：]\s*(.+)$""".r
  private val DislikePrefix =
    """^(讨厌的(?:食物|人|事|东西|饮料|歌|游戏|活动)?|不喜欢的(?:食物|人|事|东西)?)\s*[:：]\s*(.+)$""".r

  private val GenericPersonHints: Set[String] =
    Set(
      "群聊里的大家",
      "大家",
      "群友",
      "朋友们",
      "所有人",
      "每个人",
      "这里个个都是人才",
      "说话又好听",
    )

  def extract(raw: String): List[InnateDraft] = {
    val lines =
      Option(raw)
        .getOrElse("")
        .linesIterator
        .map(_.trim)
        .filter(_.nonEmpty)
        .filterNot(_.startsWith("#"))
        .toList
    val out = List.newBuilder[InnateDraft]
    lines.foreach {
      case LikePrefix(label, body) =>
        splitTopics(body).foreach { topic =>
          if (!isGenericPerson(topic)) {
            out += InnateDraft(
              topic = topic.take(80),
              valence = 70,
              engagement = 65,
              reason = s"人设：$label",
              keywords = List(topic),
            )
          }
        }
      case DislikePrefix(label, body) =>
        splitTopics(body).foreach { topic =>
          if (!isGenericPerson(topic)) {
            out += InnateDraft(
              topic = topic.take(80),
              valence = -80,
              engagement = 75,
              reason = s"人设：$label",
              keywords = List(topic),
            )
          }
        }
      case _ => ()
    }
    out.result().groupBy(_.topicKey).values.map(_.head).toList.sortBy(_.topicKey)
  }

  private[preference] def splitTopics(body: String): List[String] =
    Option(body)
      .getOrElse("")
      .split(Array('、', '，', ',', '/', '|', '；', ';'))
      .iterator
      .map(_.trim)
      .map(stripTrailingClause)
      .filter(_.length >= 2)
      .filterNot(isGenericPerson)
      .toList
      .distinct

  private def stripTrailingClause(raw: String): String = {
    val cut = raw.indexWhere(ch => ch == '—' || ch == '–' || ch == '(' || ch == '（')
    val base = if (cut > 0) raw.substring(0, cut) else raw
    base
      .replaceAll("""(说是朋友.*|但一直.*|感情有点复杂.*)$""", "")
      .trim
  }

  private def isGenericPerson(topic: String): Boolean = {
    val t = topic.trim
    if (t.isEmpty) true
    else
      GenericPersonHints.exists(h => t == h || t.startsWith(h) || t.contains("个个都是人才"))
  }
}
