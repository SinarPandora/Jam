package o.lartifa.jam.llm.gate

/**
 * 弱相关性：问句 / 接 bot / CQ reply（纯函数）。
 */
object WeakRelevance {

  private val QuestionHints =
    List("？", "?", "吗", "呢", "么", "嘛", "啥", "怎么", "怎样", "为何", "为什么", "哪")

  def isRelevant(message: String, lastWasBot: Boolean): Boolean = {
    val text = Option(message).getOrElse("")
    if (text.isBlank) false
    else if (lastWasBot) true
    else if (text.contains("[CQ:reply")) true
    else QuestionHints.exists(text.contains)
  }
}
