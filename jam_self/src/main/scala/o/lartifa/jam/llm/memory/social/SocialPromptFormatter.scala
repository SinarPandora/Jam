package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{ChatTopicCardRecord, SocialProfileFactRecord, SocialRelationRecord}

/**
 * 把「小饭桌座位图」拼成静默背景文本；熟度/喜好翻成自然语言，不输出分值。
 */
object SocialPromptFormatter {

  val DefaultHeader: String =
    "关于在场的人与他们之间的关系（仅作静默背景参考，没聊到不要主动翻旧账）："

  def format(
    seat: SocialSeatContext,
    settings: SocialSettings,
  ): String = {
    val maxChars = math.max(40, settings.maxPromptChars)
    val parts = List.newBuilder[String]

    seat.speaker.foreach { s =>
      parts += s"当前说话人：${formatPerson(s.profile.qqId, s.profile, s.facts, s.highlightedAliases, s.suppressedAliases)}"
    }

    if (seat.others.nonEmpty) {
      val lines = seat.others.map { o =>
        s"- ${formatPerson(o.profile.qqId, o.profile, o.facts, o.highlightedAliases, o.suppressedAliases)}"
      }
      parts += ("在场/刚提到的人：\n" + lines.mkString("\n"))
    }

    val namesByQq: Map[Long, String] =
      seat.extraNamesByQq ++
        (seat.speaker.toList ++ seat.others).map { p =>
          val label =
            Option(p.profile.preferredName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${p.profile.qqId}")
          p.profile.qqId -> label
        }.toMap

    val rels = seat.relations.take(math.max(0, settings.maxRelations))
    if (rels.nonEmpty) {
      val lines = rels.map(formatRelation(_, namesByQq))
      parts += ("他们之间：" + lines.mkString("；"))
    }

    val cards = seat.topicFallback.take(math.max(0, settings.topicFallbackCards))
    if (cards.nonEmpty) {
      val lines = cards.map(formatTopicCard)
      parts += ("他刚参与的本群话题：" + lines.mkString("；"))
    }

    if (seat.pendingMentions.nonEmpty) {
      val lines = seat.pendingMentions.take(2).map(formatPending(_, namesByQq))
      parts += ("刚听群友提过但还没认出本人：" + lines.mkString("；"))
    }

    val selfBits = List.newBuilder[String]
    val selfAliases = seat.selfAliases.map(_.trim).filter(_.nonEmpty).distinct.take(4)
    if (selfAliases.nonEmpty) {
      selfBits += s"群友偶尔会叫你：${selfAliases.mkString("/")}"
    }
    seat.selfFacts.take(3).foreach { f =>
      val c = Option(f.content).map(_.trim).filter(_.nonEmpty)
      c.foreach(selfBits += _)
    }
    seat.selfRelations.take(3).foreach { r =>
      selfBits += formatRelation(r, namesByQq)
    }
    val selfLine = selfBits.result().filter(_.nonEmpty)
    if (selfLine.nonEmpty) {
      parts += (
        "关于你自己（群聊新记下的关系/外号/经历，不覆盖常驻人设）：" +
          selfLine.mkString("；")
      )
    }

    val baseBody = parts.result().filter(_.trim.nonEmpty).mkString("\n")
    seat.rosterHint.map(_.trim).filter(_.nonEmpty) match {
      case None =>
        clip(baseBody, maxChars)
      case Some(roster) =>
        // 按需群成员统计优先保留，避免被前面的在场人详情截断
        val cappedRoster = clip(roster, maxChars)
        val remain = maxChars - cappedRoster.length - 1
        if (remain <= 20 || baseBody.isEmpty) cappedRoster
        else s"$cappedRoster\n${clip(baseBody, remain)}"
    }
  }

  def formatPerson(
    qqId: Long,
    profile: o.lartifa.jam.database.SocialProfileRecord,
    facts: List[SocialProfileFactRecord],
    highlightedAliases: List[String] = Nil,
    suppressedAliases: List[String] = Nil,
  ): String = {
    val name =
      Option(profile.preferredName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户$qqId")
    val tone = describeTone(profile.familiarity, profile.affinity, profile.stance)
    val blocked = suppressedAliases.map(_.trim).filter(_.nonEmpty)
    val allAliases =
      SocialAliasCodec
        .decode(profile.aliases)
        .map(_.trim)
        .filter(_.nonEmpty)
        .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
    val hit =
      highlightedAliases
        .map(_.trim)
        .filter(a => a.nonEmpty && !a.equalsIgnoreCase(name))
        .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
    val rest =
      allAliases
        .filterNot(a => a.equalsIgnoreCase(name) || hit.exists(_.equalsIgnoreCase(a)))
        .filter(_.length <= 12)
        .take(2)
    val extras = (hit ++ rest).distinct.take(3)
    val aliasNote =
      if (extras.isEmpty) ""
      else s"也叫：${extras.mkString("/")}；"
    val factBits =
      facts
        .filter(f => SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster || f.content.trim.nonEmpty)
        .sortBy { f =>
          val isMaster = if (SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster) 0 else 1
          val ts = Option(f.lastConfirmedAt)
          val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
          val nano = ts.map(-_.getNano).getOrElse(0)
          (isMaster, sec, nano, -f.id)
        }
        .take(3)
        .map(_.content.trim)
        .filter(_.nonEmpty)
    val factText =
      if (factBits.isEmpty) ""
      else "；" + factBits.mkString("；")
    s"$name（$aliasNote$tone）$factText"
  }

  def describeTone(familiarity: Int, affinity: Int, stance: String): String = {
    val tier = FamiliarityTier.label(FamiliarityTier.fromScore(familiarity))
    val feel =
      if (affinity >= 25) "挺有好感"
      else if (affinity >= 8) "觉得还行"
      else if (affinity <= -25) "有点别扭"
      else if (affinity <= -8) "保持距离"
      else "态度平常"
    val stanceText = Option(stance).map(_.trim).filter(_.nonEmpty)
    stanceText match {
      case Some(s) => s"$tier，$feel，$s"
      case None    => s"$tier，$feel"
    }
  }

  private def formatRelation(r: SocialRelationRecord, namesByQq: Map[Long, String]): String = {
    val a = namesByQq.getOrElse(r.userA, s"用户${r.userA}")
    val b = namesByQq.getOrElse(r.userB, s"用户${r.userB}")
    s"${a}与${b}：${Option(r.relation).map(_.trim).getOrElse("")}"
  }

  private def formatTopicCard(c: ChatTopicCardRecord): String = {
    val title = Option(c.title).map(_.trim).filter(_.nonEmpty).getOrElse("话题")
    val summary = Option(c.summary).map(_.trim).getOrElse("")
    val short =
      if (summary.length > 40) summary.take(40) + "…"
      else summary
    if (short.isEmpty) title else s"$title（$short）"
  }

  private def formatPending(
    p: o.lartifa.jam.database.SocialPendingProfileRecord,
    namesByQq: Map[Long, String],
  ): String = {
    val factBits = SocialAliasCodec.decode(p.facts).take(2)
    val relBit = Option(p.relationHint).map(_.trim).filter(_.nonEmpty).map { rel =>
      if (p.introducerQq > 0) {
        val intro = namesByQq.getOrElse(p.introducerQq, s"用户${p.introducerQq}")
        s"与${intro}：$rel"
      } else rel
    }
    val detail = (factBits ++ relBit.toList).mkString("；")
    if (detail.isEmpty) p.name else s"${p.name}（$detail）"
  }

  private def clip(raw: String, max: Int): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.length <= max) t
    else t.take(max).trim + "…"
  }
}
