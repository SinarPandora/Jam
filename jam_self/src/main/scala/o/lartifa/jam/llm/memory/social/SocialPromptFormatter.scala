package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{
  ChatTopicCardRecord,
  SocialPendingProfileRecord,
  SocialProfileFactRecord,
  SocialProfileRecord,
  SocialRelationRecord,
}

/**
 * 把「小饭桌座位图」拼成静默背景文本；熟度/喜好翻成自然语言，不输出分值。
 */
object SocialPromptFormatter {

  val DefaultHeader: String =
    "关于在场的人与他们之间的关系（仅作静默背景参考，没聊到不要主动翻旧账）："

  val PraiseHeader: String =
    "关于在场的人与他们的闪光点（对方正在求夸或问评价；请挑下面真实记录的亮点或眼前聊天细节，按好感偏心地自然夸，没有具体抓手就俏皮嘴甜带过，绝不编造不存在的事）："

  def format(
    seat: SocialSeatContext,
    settings: SocialSettings,
  ): String = {
    val maxChars =
      if (seat.praiseMode) math.max(settings.maxPromptChars, 560)
      else math.max(40, settings.maxPromptChars)
    val parts = List.newBuilder[String]

    seat.speaker.foreach { s =>
      parts += s"当前说话人：${formatPerson(s.profile.qqId, s.profile, s.facts, s.highlightedAliases, s.suppressedAliases, s.merits, seat.masterIds)}"
    }

    if (seat.others.nonEmpty) {
      val lines = seat.others.map { o =>
        s"- ${formatPerson(o.profile.qqId, o.profile, o.facts, o.highlightedAliases, o.suppressedAliases, o.merits, seat.masterIds)}"
      }
      parts += ("在场/刚提到的人：\n" + lines.mkString("\n"))
    }

    val namesByQQ: Map[Long, String] =
      seat.extraNamesByQQ ++
        (seat.speaker.toList ++ seat.others).map { p =>
          val label =
            SocialNameGuard
              .sanitizeDisplayName(p.profile.preferredName, p.profile.qqId, seat.masterIds)
              .getOrElse(s"用户${p.profile.qqId}")
          p.profile.qqId -> label
        }.toMap

    val rels = seat.relations.take(math.max(0, settings.maxRelations))
    if (rels.nonEmpty) {
      val lines = rels.map(formatRelation(_, namesByQQ))
      parts += ("他们之间：" + lines.mkString("；"))
    }

    val cards = seat.topicFallback.take(math.max(0, settings.topicFallbackCards))
    if (cards.nonEmpty) {
      val lines = cards.map(formatTopicCard)
      parts += ("他刚参与的本群话题：" + lines.mkString("；"))
    }

    if (seat.pendingMentions.nonEmpty) {
      val lines = seat.pendingMentions.take(2).map(formatPending(_, namesByQQ))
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
      selfBits += formatRelation(r, namesByQQ)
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
    profile: SocialProfileRecord,
    facts: List[SocialProfileFactRecord],
    highlightedAliases: List[String] = Nil,
    suppressedAliases: List[String] = Nil,
    merits: List[SocialProfileFactRecord] = Nil,
    masterIds: Set[Long] = Set.empty,
  ): String = {
    val name =
      SocialNameGuard
        .sanitizeDisplayName(profile.preferredName, qqId, masterIds)
        .getOrElse(s"用户$qqId")
    val safeStance =
      if (SocialKinds.normalizeSource(profile.stanceSource) == SocialKinds.SourceMaster) profile.stance
      else SocialNameGuard.sanitizeStance(profile.stance, qqId, masterIds)
    val tone = describeTone(profile.familiarity, profile.affinity, safeStance)
    val blocked = suppressedAliases.map(_.trim).filter(_.nonEmpty)
    val allAliases =
      SocialAliasCodec
        .decode(profile.aliases)
        .map(_.trim)
        .filter(_.nonEmpty)
        .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
        .filterNot(SocialNameGuard.isBlockedAddressName(_, qqId, masterIds))
    val hit =
      highlightedAliases
        .map(_.trim)
        .filter(a => a.nonEmpty && !a.equalsIgnoreCase(name))
        .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
        .filterNot(SocialNameGuard.isBlockedAddressName(_, qqId, masterIds))
    val rest =
      allAliases
        .filterNot(a => a.equalsIgnoreCase(name) || hit.exists(_.equalsIgnoreCase(a)))
        .filter(_.length <= 12)
        .take(2)
    val extras = (hit ++ rest).distinct.take(3)
    val aliasNote =
      if (extras.isEmpty) ""
      else s"也叫：${extras.mkString("/")}；"
    val usable =
      facts.filter(f =>
        f.content.trim.nonEmpty &&
          !SocialNameGuard.isUnsafeNamingFact(f.kind, f.content, qqId, masterIds, f.source),
      )
    val (coldFacts, hotFacts) = usable.partition(f => SocialKinds.isCold(f.memoryTier))
    val hotBits =
      hotFacts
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
    val coldBits =
      coldFacts
        .sortBy { f =>
          val ts = Option(f.lastConfirmedAt)
          val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
          (-math.max(1, f.confirmCount), sec, -f.id)
        }
        .take(2)
        .map(_.content.trim)
        .filter(_.nonEmpty)
    val meritBits =
      merits.iterator
        .map(_.content.trim)
        .filter(_.nonEmpty)
        .distinct
        .take(3)
        .toList
    val hotText = if (hotBits.isEmpty) "" else "；" + hotBits.mkString("；")
    val meritText =
      if (meritBits.isEmpty) ""
      else s"；亮点/长处：${meritBits.mkString("；")}"
    val coldText =
      if (coldBits.isEmpty) ""
      else s"；过往记得：${coldBits.mkString("；")}"
    s"$name（$aliasNote$tone）$hotText$meritText$coldText"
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

  private def formatRelation(r: SocialRelationRecord, namesByQQ: Map[Long, String]): String = {
    val a = namesByQQ.getOrElse(r.userA, s"用户${r.userA}")
    val b = namesByQQ.getOrElse(r.userB, s"用户${r.userB}")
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
    p: SocialPendingProfileRecord,
    namesByQQ: Map[Long, String],
  ): String = {
    val factBits = SocialAliasCodec.decode(p.facts).take(2)
    val relBit = Option(p.relationHint).map(_.trim).filter(_.nonEmpty).map { rel =>
      if (p.introducerQQ > 0) {
        val intro = namesByQQ.getOrElse(p.introducerQQ, s"用户${p.introducerQQ}")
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
