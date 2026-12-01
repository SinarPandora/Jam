package o.lartifa.jam.onebot.cq

/**
 * 引用回复展开：从 CQ 取出 reply id，并把被引用正文拼进当前消息。
 * 查库 / get_msg 在调用方；此处只做纯解析 / 拼装。
 */
object ReplyExpand {

  /** `[CQ:reply,id=123]` / 带其它参数时也能抓 id */
  private val ReplyId =
    """\[CQ:reply,(?:[^\[\]]*?,)?id=([^,\]]+)[^\]]*\]""".r

  private val MaxQuoteChars: Int = 2000

  def extractIds(message: String): List[Long] =
    ReplyId
      .findAllMatchIn(Option(message).getOrElse(""))
      .flatMap { m =>
        val raw = m.group(1).trim
        raw.toLongOption
      }
      .toList
      .distinct

  def containsReply(message: String): Boolean =
    extractIds(message).nonEmpty

  /**
   * 把文中每个 reply CQ 换成 resolve(id) 的引用正文；resolve 失败则保留原 CQ。
   */
  def expand(message: String, resolve: Long => Option[String]): String = {
    val src = Option(message).getOrElse("")
    if (src.isEmpty || !containsReply(src)) src
    else
      ReplyId.replaceAllIn(
        src,
        m => {
          val id = m.group(1).trim.toLongOption
          id.flatMap(resolve).map(java.util.regex.Matcher.quoteReplacement).getOrElse(m.matched)
        },
      )
  }

  /** 给模型看的引用块：谁说的 + 正文（过长截断） */
  def formatQuote(senderName: String, text: String): String = {
    val who = Option(senderName).map(_.trim).filter(_.nonEmpty).getOrElse("有人")
    val body = clip(Option(text).map(_.trim).getOrElse(""))
    if (body.isEmpty) s"[引用]$who：（空）"
    else s"[引用]$who：$body"
  }

  def clip(text: String, max: Int = MaxQuoteChars): String = {
    val t = Option(text).getOrElse("")
    if (t.length <= max) t
    else t.take(max) + "…"
  }
}
