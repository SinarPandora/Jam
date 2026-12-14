package o.lartifa.jam.onebot.cq

/**
 * 引用回复与 @ 展开：从 CQ 取出 reply / at，并把被引用正文、被 @ 人名拼进当前消息。
 * 查库 / get_msg 在调用方；此处只做纯解析 / 拼装。
 */
object ReplyExpand {

  /** `[CQ:reply,id=123]` / 带其它参数时也能抓 id */
  private val ReplyId =
    """\[CQ:reply,(?:[^\[\]]*?,)?id=([^,\]]+)[^\]]*\]""".r

  /** `[CQ:at,qq=123]` / `[CQ:at,qq=123,name=真葱]` */
  private val AtCq =
    """\[CQ:at,([^\]]*)\]""".r

  private val AtQQParam =
    """(?:^|,)qq=(\d+)(?:,|$)""".r.unanchored

  private val AtNameParam =
    """(?:^|,)name=([^,\]]+)(?:,|$)""".r.unanchored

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

  /** 正文里所有 `[CQ:at,qq=…]` 的 QQ 号（去重，保持出现顺序）。 */
  def extractAtQQIds(message: String): List[Long] = {
    val out = scala.collection.mutable.LinkedHashSet.empty[Long]
    AtCq.findAllMatchIn(Option(message).getOrElse("")).foreach { m =>
      AtQQParam.findFirstMatchIn(m.group(1)).foreach { qq =>
        qq.group(1).toLongOption.filter(_ > 0).foreach(out.add)
      }
    }
    out.toList
  }

  def containsAtBot(message: String, selfId: Long): Boolean =
    selfId > 0 && Option(message).exists(_.contains(Cq.At(selfId).toCq))

  /** 是否 @ 了别人（排除机器人自己）。 */
  def atsOthersNotBot(message: String, selfId: Long): Boolean =
    extractAtQQIds(message).exists(id => id != selfId)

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

  /**
   * 把 `[CQ:at,…]` 换成 `@名字`：
   * 优先 resolveName（闲聊侧应传入社交首选称呼）、其次 CQ 自带 name、都没有则 `@QQ号`。
   * CQ `name=` 往往是群名片，不能压过已知首选称呼。
   */
  def expandMentions(message: String, resolveName: Long => Option[String]): String = {
    val src = Option(message).getOrElse("")
    if (src.isEmpty || !AtCq.findFirstIn(src).isDefined) src
    else
      AtCq.replaceAllIn(
        src,
        m => {
          val params = m.group(1)
          val qq = AtQQParam.findFirstMatchIn(params).flatMap(_.group(1).toLongOption)
          val fromCq = AtNameParam.findFirstMatchIn(params).map(_.group(1).trim).filter(_.nonEmpty)
          val label =
            qq.flatMap(resolveName).map(_.trim).filter(_.nonEmpty)
              .orElse(fromCq)
              .orElse(qq.map(_.toString))
              .getOrElse("有人")
          java.util.regex.Matcher.quoteReplacement("@" + label)
        },
      )
  }

  /**
   * `[引用]…` 与紧随其后的 `@` / `[CQ:at…]` 粘在同一行时，在引用块后插入换行。
   * 只切开 @ 与未展开的 at，避免把引用正文里的 `[CQ:image…]` 误拆到当前说话人行。
   */
  def separateQuoteBody(message: String): String = {
    val src = Option(message).getOrElse("")
    if (src.isEmpty || src.indexOf('\n') >= 0) src
    else {
      val cut = Seq(src.indexOf('@'), src.indexOf("[CQ:at")).filter(_ > 0).sorted.headOption
      cut match {
        case Some(i) => src.substring(0, i) + "\n" + src.substring(i)
        case None    => src
      }
    }
  }

  /** 引用展开 → @ 展开 → 引用与正文换行分隔。 */
  def expandForChat(
    message: String,
    resolveQuote: Long => Option[String],
    resolveAtName: Long => Option[String],
  ): String =
    separateQuoteBody(expandMentions(expand(message, resolveQuote), resolveAtName))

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
