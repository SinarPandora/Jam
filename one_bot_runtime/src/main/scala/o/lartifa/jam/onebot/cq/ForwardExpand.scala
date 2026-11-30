package o.lartifa.jam.onebot.cq

/**
 * 合并转发展开：从 CQ 取出 forward id，并把节点拼成可读正文。
 * 网络请求在 BotApi；此处只做纯解析 / 拼装。
 */
object ForwardExpand {

  final case class Node(userId: Long, nickname: String, text: String)

  /** `[CQ:forward,id=xxx]` / 带其它参数时也能抓 id */
  private val ForwardId =
    """\[CQ:forward,(?:[^\[\]]*?,)?id=([^,\]]+)[^\]]*\]""".r

  private val MaxExpandedChars: Int = 4000

  def extractIds(message: String): List[String] =
    ForwardId
      .findAllMatchIn(Option(message).getOrElse(""))
      .map(_.group(1).trim)
      .filter(_.nonEmpty)
      .toList
      .distinct

  def containsForward(message: String): Boolean =
    extractIds(message).nonEmpty

  /**
   * 把文中每个 forward CQ 换成 resolve(id) 的正文；resolve 失败则保留原 CQ。
   */
  def expand(message: String, resolve: String => Option[String]): String = {
    val src = Option(message).getOrElse("")
    if (src.isEmpty || !containsForward(src)) src
    else {
      val replaced = ForwardId.replaceAllIn(
        src,
        m => {
          val id = m.group(1).trim
          resolve(id).map(java.util.regex.Matcher.quoteReplacement).getOrElse(m.matched)
        },
      )
      clip(replaced)
    }
  }

  def formatNodes(nodes: List[Node]): String = {
    val body = nodes
      .map { n =>
        val who =
          if (n.nickname.nonEmpty) s"${n.nickname}(${n.userId})"
          else if (n.userId != 0L) n.userId.toString
          else "未知"
        val text = Option(n.text).map(_.trim).getOrElse("")
        if (text.isEmpty) s"$who：（空）"
        else s"$who：$text"
      }
      .mkString("\n")
    if (body.isEmpty) "[合并转发]（无内容）"
    else s"[合并转发]\n$body"
  }

  def clip(text: String, max: Int = MaxExpandedChars): String = {
    val t = Option(text).getOrElse("")
    if (t.length <= max) t
    else t.take(max) + "…"
  }
}
