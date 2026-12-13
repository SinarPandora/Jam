package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{MessageRecord, SocialPendingProfileRecord, SocialProfileRecord}
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo

import scala.collection.mutable
import scala.util.matching.Regex

/**
 * 从本轮消息与近景历史解析「在场人物」QQ 号（排除 Bot 自身）。
 */
object SocialParticipantResolver {

  private val AtQQ: Regex = """\[CQ:at,(?:[^\[\]]*?,)?qq=(\d+)[^\]]*\]""".r
  private val SelfIntro: Regex =
    """(?:以后叫我|可以叫我|请叫我|叫我|我是|我叫)\s*([^\s，。！？,!?；;：:「」""''（）()]{2,16})""".r

  /**
   * 点名句式：把「认识习吗 / 习是谁」里的称呼抽出来做精确匹配。
   * 单字外号只走这条路，避免「大家好」误撞「好」。
   */
  private val MentionFrames: List[Regex] = List(
    """认识\s*([^\s，。！？,.!?、@]{1,16})\s*(?:吗|么|嘛|不)""".r,
    """认识不认识\s*([^\s，。！？,.!?、@]{1,16})""".r,
    """(?:你)?(?:还)?(?:记不记得|记得|知道|了解)\s*([^\s，。！？,.!?、@]{1,16})\s*(?:吗|么|嘛)?""".r,
    """([^\s，。！？,.!?、@]{1,16})\s*(?:是谁|谁啊|谁呀|啥人|什么人)""".r,
    """谁(?:是|叫)\s*([^\s，。！？,.!?、@]{1,16})""".r,
  )

  final case class ResolvedPeople(
    speakerId: Long,
    relatedIds: List[Long],
    /** 点名句式精确命中的外号（按 QQ），供座位图高亮「也叫」 */
    matchedAliasesByQQ: Map[Long, List[String]] = Map.empty,
  )

  def resolve(
    event: ChatMessage,
    currentText: String,
    history: Seq[MessageRecord],
    profiles: Seq[SocialProfileRecord],
    maxRelated: Int,
  ): ResolvedPeople = {
    val botId = event.selfId
    val speaker = event.senderId
    val maxN = math.max(0, maxRelated)
    val ordered = mutable.LinkedHashSet.empty[Long]
    val matchedAliases = mutable.LinkedHashMap.empty[Long, mutable.LinkedHashSet[String]]

    def add(id: Long): Unit =
      if (id > 0 && id != botId && id != speaker) ordered.add(id)

    def noteAlias(id: Long, name: String): Unit =
      if (id > 0 && id != botId && id != speaker) {
        matchedAliases.getOrElseUpdate(id, mutable.LinkedHashSet.empty).add(name)
      }

    // 1) @ 与引用：同时扫描原始消息与展开后文本，避免 expandReplies 替换掉 CQ:reply 后丢掉原发言人
    val cqSources =
      List(Option(event.message), Option(event.rawMessage), Option(currentText)).flatten
        .filter(_.nonEmpty)
        .distinct
    cqSources.foreach { src =>
      AtQQ.findAllMatchIn(src).foreach { m =>
        m.group(1).toLongOption.foreach(add)
      }
    }
    val replyIds = cqSources.flatMap(ReplyExpand.extractIds).toSet
    history.foreach { r =>
      if (replyIds.contains(r.messageId)) add(r.senderId)
    }

    val texts =
      (Option(currentText).getOrElse("") :: history.take(3).map(r => Option(r.message).getOrElse("")).toList)
        .map(_.trim)
        .filter(_.nonEmpty)

    // 2) 点名句式抽词 → 外号精确匹配（含单字），优先入座
    val mentionQueries = texts.flatMap(extractMentionQueryNames).distinct
    val exactHits = matchAliasesExact(mentionQueries, profiles, botId, speaker)
    exactHits.foreach { case (qq, name) =>
      add(qq)
      noteAlias(qq, name)
    }

    // 3) 外号 / 首选称呼子串命中正文与近 3 条历史（单字仍走边界规则）
    val aliasHits = matchAliases(texts, profiles, botId, speaker)
    aliasHits.foreach(add)

    // 4) 近 4 条历史活跃说话人补位
    history.take(4).foreach(r => add(r.senderId))

    ResolvedPeople(
      speakerId = speaker,
      relatedIds = ordered.iterator.take(maxN).toList,
      matchedAliasesByQQ = matchedAliases.iterator.map { case (k, v) => k -> v.toList }.toMap,
    )
  }

  /** 从「认识 X 吗 / X 是谁 / 夸夸 X」等句式抽出被点名的称呼（可含单字）。 */
  def extractMentionQueryNames(text: String): List[String] = {
    val src = Option(text).map(_.trim).getOrElse("")
    if (src.isEmpty) Nil
    else {
      val fromMention =
        MentionFrames
          .flatMap(_.findAllMatchIn(src).map(m => cleanMentionName(m.group(1))))
          .flatten
      val fromPraise = SocialPraiseIntent.extractPraiseTargets(src)
      (fromMention ++ fromPraise).distinct
    }
  }

  private def cleanMentionName(raw: String): Option[String] = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    val stripped = trimmed
      .replaceAll("""^[「『"“']""", "")
      .replaceAll("""[」』"”'的啊呀呢吗吧么]+$""", "")
      .trim
    if (stripped.isEmpty || stripped == "人" || stripped == "群友" || stripped == "个人") None
    else if (stripped.length > 16) None
    else Some(stripped)
  }

  /**
   * 点名抽词后的精确匹配：称呼与 preferredName/aliases 全等（忽略大小写），允许单字。
   * 同一称呼对应多个 QQ 时整组放弃，避免误绑。
   */
  def matchAliasesExact(
    names: Seq[String],
    profiles: Seq[SocialProfileRecord],
    botId: Long,
    speakerId: Long,
  ): List[(Long, String)] = {
    val keys = names.iterator.map(_.trim).filter(_.nonEmpty).map(_.toLowerCase).toList.distinct
    if (keys.isEmpty || profiles.isEmpty) Nil
    else {
      val out = mutable.LinkedHashSet.empty[(Long, String)]
      keys.foreach { key =>
        val hits = profiles.iterator
          .filter(p => p.qqId > 0 && p.qqId != botId && p.qqId != speakerId)
          .flatMap { p =>
            val pNames =
              (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases))
                .map(_.trim)
                .filter(_.nonEmpty)
                .distinct
            pNames.collect {
              case n if n.equalsIgnoreCase(key) => (p.qqId, n)
            }
          }
          .toList
        val distinctQQ = hits.map(_._1).distinct
        if (distinctQQ.size == 1) hits.headOption.foreach(out.add)
      }
      out.toList
    }
  }

  /**
   * 较长外号优先，避免短串误撞。
   * 长度 1 的外号只有整词边界或「@外号」才算命中。
   */
  def matchAliases(
    texts: Seq[String],
    profiles: Seq[SocialProfileRecord],
    botId: Long,
    speakerId: Long,
  ): List[Long] = {
    val candidates =
      profiles.iterator
        .filter(p => p.qqId > 0 && p.qqId != botId && p.qqId != speakerId)
        .flatMap { p =>
          val names =
            (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases))
              .map(_.trim)
              .filter(_.nonEmpty)
              .distinct
          names.map(n => (n, p.qqId))
        }
        .toList
        .sortBy(-_._1.length)

    val hit = mutable.LinkedHashSet.empty[Long]
    texts.foreach { text =>
      candidates.foreach { case (name, qq) =>
        if (!hit.contains(qq) && aliasHitInText(text, name)) hit.add(qq)
      }
    }
    hit.toList
  }

  private[social] def aliasHitInText(text: String, name: String): Boolean = {
    val t = Option(text).getOrElse("")
    val n = Option(name).map(_.trim).getOrElse("")
    if (t.isEmpty || n.isEmpty) false
    else if (n.length >= 2) t.contains(n)
    else {
      // 单字：要求紧邻 @ 或被空白/标点包住，降低误撞
      val idx = t.indexOf(n)
      if (idx < 0) false
      else {
        val beforeOk = idx == 0 || !t.charAt(idx - 1).isLetterOrDigit
        val afterOk = idx + n.length >= t.length || !t.charAt(idx + n.length).isLetterOrDigit
        beforeOk && afterOk
      }
    }
  }

  /** 从文本批量提取 [CQ:at,qq=...] 里的 QQ 号（排除指定集合）。 */
  def extractAtQQIds(texts: Seq[String], exclude: Set[Long] = Set.empty): List[Long] = {
    val out = mutable.LinkedHashSet.empty[Long]
    texts.foreach { t =>
      AtQQ.findAllMatchIn(Option(t).getOrElse("")).foreach { m =>
        m.group(1).toLongOption.foreach { id =>
          if (id > 0 && !exclude.contains(id)) out.add(id)
        }
      }
    }
    out.toList
  }

  /**
   * 用群成员名片/昵称在文本里做「唯一」匹配（忽略单字与群内重名，避免误绑）。
   */
  def matchGroupMembers(
    texts: Seq[String],
    members: Seq[GroupMemberInfo],
    excludeIds: Set[Long] = Set.empty,
  ): List[GroupMemberInfo] = {
    val usableTexts = texts.map(t => Option(t).map(_.trim).getOrElse("")).filter(_.nonEmpty)
    if (usableTexts.isEmpty || members.isEmpty) Nil
    else {
      val nameToUsers = mutable.HashMap.empty[String, mutable.HashSet[Long]]
      val memberById = mutable.LinkedHashMap.empty[Long, GroupMemberInfo]
      val rawNamesByUser = mutable.HashMap.empty[Long, List[String]]

      members.foreach { m =>
        if (m.userId > 0) {
          memberById.put(m.userId, m)
          val names = List(Option(m.card), Option(m.nickname)).flatten
            .map(_.trim)
            .filter(_.length >= 2)
            .distinct
          rawNamesByUser.put(m.userId, names)
          names.foreach { n =>
            val key = n.toLowerCase
            nameToUsers.getOrElseUpdate(key, mutable.HashSet.empty).add(m.userId)
          }
        }
      }

      // 只保留全群唯一对应的名片/昵称，按长度降序优先匹配
      val uniqueCandidates =
        rawNamesByUser.iterator
          .filterNot { case (uid, _) => excludeIds.contains(uid) }
          .flatMap { case (uid, names) =>
            names.collect {
              case n if nameToUsers.get(n.toLowerCase).exists(_.size == 1) => (n, uid)
            }
          }
          .toList
          .sortBy(-_._1.length)

      val hits = mutable.LinkedHashSet.empty[Long]
      usableTexts.foreach { text =>
        uniqueCandidates.foreach { case (name, uid) =>
          if (!hits.contains(uid) && text.contains(name)) hits.add(uid)
        }
      }
      hits.iterator.flatMap(memberById.get).toList
    }
  }

  /**
   * 按候选称呼/外号做精准唯一绑定：先查已有档案，再查群成员列表；命中多个不同 QQ 则放弃。
   */
  def resolveUniqueQQByNames(
    names: Seq[String],
    profiles: Seq[SocialProfileRecord],
    members: Seq[GroupMemberInfo],
    botId: Long = 0L,
  ): Option[Long] = {
    val keys = names.map(n => Option(n).map(_.trim.toLowerCase).getOrElse("")).filter(_.length >= 2).toSet
    if (keys.isEmpty) None
    else {
      val profileHits = profiles.iterator
        .filter(p => p.qqId > 0 && p.qqId != botId)
        .filter { p =>
          val pNames = (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases))
            .map(_.trim.toLowerCase)
            .filter(_.length >= 2)
          pNames.exists(keys.contains)
        }
        .map(_.qqId)
        .toSet
      if (profileHits.size == 1) profileHits.headOption
      else if (profileHits.size > 1) None
      else {
        val memberHits = members.iterator
          .filter(m => m.userId > 0 && m.userId != botId)
          .filter { m =>
            val mNames = List(Option(m.card), Option(m.nickname)).flatten
              .map(_.trim.toLowerCase)
              .filter(_.length >= 2)
            mNames.exists(keys.contains)
          }
          .map(_.userId)
          .toSet
        if (memberHits.size == 1) memberHits.headOption else None
      }
    }
  }

  private val SelfIntroTail: Regex =
    """(就行|就好|好了|就可以|可以了|吧|啊|呀|哦|啦|哈|咯|呢)+$""".r

  /** 从当前句提取明确的「我是/叫我 xxx」自报家门称呼（供认领待认领草稿）。 */
  def extractSelfIntroNames(text: String): List[String] = {
    val src = Option(text).getOrElse("")
    SelfIntro
      .findAllMatchIn(src)
      .map(m => SelfIntroTail.replaceFirstIn(m.group(1).trim, "").trim)
      .filter(s => s.length >= 2 && s.length <= 16)
      .toList
      .distinct
  }

  /**
   * 在当前正文与近景历史里匹配同群待认领人物。
   * 默认只子串匹配长度 >= 2 的名字；点名句式抽到的称呼可精确匹配单字。
   */
  def matchPendingMentions(
    texts: Seq[String],
    pending: Seq[SocialPendingProfileRecord],
    limit: Int = 2,
  ): List[SocialPendingProfileRecord] = {
    val usableTexts = texts.map(t => Option(t).map(_.trim).getOrElse("")).filter(_.nonEmpty)
    if (usableTexts.isEmpty || pending.isEmpty || limit <= 0) Nil
    else {
      val exactKeys =
        usableTexts.flatMap(extractMentionQueryNames).map(_.toLowerCase).toSet
      pending.iterator
        .filter { p =>
          val names = (Option(p.name).toList ++ SocialAliasCodec.decode(p.aliases))
            .map(_.trim)
            .filter(_.nonEmpty)
          names.exists { n =>
            if (n.length >= 2) usableTexts.exists(_.contains(n))
            else exactKeys.contains(n.toLowerCase)
          }
        }
        .take(limit)
        .toList
    }
  }
}
