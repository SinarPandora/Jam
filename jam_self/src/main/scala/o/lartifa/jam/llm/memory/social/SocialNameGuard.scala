package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.database.SocialProfileRecord

import scala.util.matching.Regex

/**
 * 防御伦理梗 / 占便宜称呼（如「爸爸」「大爸爸」「你爹」「老公」「非主人称主人」）：
 * 同时拦住社交记忆写库（preferred_name / aliases / address / stance / relations / pending）
 * 与对话展示层回退到 QQ 群名片。平辈亲切称呼（哥哥/姐姐/妹妹/弟弟）与「神父」「猫娘」「酸奶」「杯爷」放行。
 */
object SocialNameGuard {

  private val CompactWs: Regex = """[\s\u200B-\u200D\uFEFF]+""".r

  private val BlockedSubstrings: List[String] = List(
    "爸",
    "爹",
    "妈",
    "义父",
    "养父",
    "亲父",
    "生父",
    "家父",
    "岳父",
    "继父",
    "义母",
    "养母",
    "亲母",
    "生母",
    "家母",
    "岳母",
    "继母",
    "婆母",
    "公爹",
    "老娘",
    "亲娘",
    "干娘",
    "后娘",
    "你娘",
    "他娘",
    "我娘",
    "爷爷",
    "老爷爷",
    "太爷",
    "太爷爷",
    "祖爷",
    "干爷",
    "亲爷",
    "你爷",
    "他爷",
    "我爷",
    "祖宗",
    "老祖宗",
    "太祖",
    "祖师爷",
    "奶奶",
    "老奶奶",
    "太奶",
    "太奶奶",
    "祖奶奶",
    "姑奶奶",
    "你奶",
    "他奶",
    "我奶",
    "外公",
    "外婆",
    "公公",
    "婆婆",
    "太公",
    "太婆",
    "老太婆",
    "老公",
    "老婆",
    "夫君",
    "相公",
    "娘子",
    "媳妇",
    "爱人",
    "亲爱的",
    "达令",
    "你老子",
    "他老子",
    "我老子",
  )

  private val BlockedExactNames: Set[String] = Set("老子")

  private val BlockedEnglishWords: Regex =
    """(?i)(?:^|[^a-z])(dad|daddy|papa|father|mom|mommy|mama|mother|husband|wife)(?:$|[^a-z])""".r

  private val MasterEnglishWord: Regex =
    """(?i)(?:^|[^a-z])master(?:$|[^a-z])""".r

  private val NamingDirectiveHints: List[String] = List(
    "叫他",
    "叫她",
    "叫ta",
    "称呼",
    "被叫",
    "喊他",
    "喊她",
    "喊ta",
    "让叫",
    "要叫",
    "管他叫",
    "管她叫",
    "叫做",
    "叫作",
    "改口",
    "自称",
    "当成",
    "认作",
    "直接叫",
    "这样叫",
  )

  private val RefusalHints: List[String] = List(
    "拒绝",
    "不叫",
    "才不叫",
    "不认",
    "反感",
    "驳回",
    "反对",
    "别叫",
    "不要叫",
  )

  private val StanceFollowHints: List[String] = List(
    "称呼",
    "叫",
    "喊",
    "玩笑",
  )

  def defaultMasterIds(): Set[Long] =
    try JamConfig.config.forMaster.masterList.toSet
    catch { case _: Throwable => Set.empty }

  private def compact(raw: String): String =
    CompactWs.replaceAllIn(Option(raw).getOrElse(""), "").toLowerCase

  private def spacedLower(raw: String): String =
    Option(raw).getOrElse("").trim.toLowerCase

  private def isMaster(qqId: Long, masterIds: Set[Long]): Boolean =
    qqId > 0L && masterIds.contains(qqId)

  def containsBlockedTerm(
    raw: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): Boolean = {
    val c = compact(raw)
    if (c.isEmpty) false
    else {
      val s = spacedLower(raw)
      val baseHit =
        BlockedExactNames.contains(c) ||
          BlockedSubstrings.exists(c.contains) ||
          BlockedEnglishWords.findFirstIn(s).isDefined
      val ownerHit =
        !isMaster(qqId, masterIds) &&
          (c.contains("主人") || MasterEnglishWord.findFirstIn(s).isDefined)
      baseHit || ownerHit
    }
  }

  /** 称呼 / 外号 / 群名片是否命中违禁词。 */
  def isBlockedAddressName(
    name: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): Boolean =
    containsBlockedTerm(name, qqId, masterIds)

  def sanitizeDisplayName(
    rawName: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): Option[String] =
    Option(rawName)
      .map(_.trim)
      .filter(n => n.nonEmpty && !isBlockedAddressName(n, qqId, masterIds))

  def sanitizePreferredOption(
    preferredName: Option[String],
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): Option[String] =
    preferredName.flatMap(sanitizeDisplayName(_, qqId, masterIds))

  def filterSafeAliases(
    aliases: Iterable[String],
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): List[String] =
    aliases.iterator
      .map(_.trim)
      .filter(a => a.nonEmpty && !isBlockedAddressName(a, qqId, masterIds))
      .toList
      .distinct

  /** 相处口吻是否包含违禁称呼，或跟随本轮刚被拦下的玩笑称呼，或引导与机器人互损/抬杠。 */
  def isUnsafeStance(
    stance: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
    droppedUnsafeNameInSameTurn: Boolean = false,
  ): Boolean = {
    val t = Option(stance).map(_.trim).getOrElse("")
    if (t.isEmpty) false
    else if (containsBlockedTerm(t, qqId, masterIds)) true
    else if (SocialBanterGuard.isBlockedAutoStance(t)) true
    else droppedUnsafeNameInSameTurn && StanceFollowHints.exists(t.contains)
  }

  def sanitizeStance(
    stance: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
  ): String =
    if (isUnsafeStance(stance, qqId, masterIds)) "" else Option(stance).map(_.trim).getOrElse("")

  /**
   * 事实是否会把违禁称呼当成该人的日常叫法或要求；
   * 主人手写条目跳过；纯描述「对方拒叫主人」这类不带引导叫法的客观记录放行。
   */
  def isUnsafeNamingFact(
    kind: String,
    content: String,
    qqId: Long = 0L,
    masterIds: Set[Long] = Set.empty,
    source: String = SocialKinds.SourceAuto,
  ): Boolean = {
    if (SocialKinds.normalizeSource(source) == SocialKinds.SourceMaster) false
    else {
      val t = Option(content).map(_.trim).getOrElse("")
      if (t.isEmpty || !containsBlockedTerm(t, qqId, masterIds)) false
      else if (SocialKinds.normalizeKind(kind) == SocialKinds.Address) true
      else {
        val lower = compact(t)
        val hasDirective = NamingDirectiveHints.exists(lower.contains)
        val hasRefusal = RefusalHints.exists(lower.contains)
        hasDirective && !hasRefusal
      }
    }
  }

  def isUnsafeBotRelation(
    userA: Long,
    userB: Long,
    relation: String,
    botSelfId: Long,
    masterIds: Set[Long] = Set.empty,
    source: String = SocialKinds.SourceAuto,
    botName: String = "",
  ): Boolean = {
    if (botSelfId <= 0L || (userA != botSelfId && userB != botSelfId)) false
    else {
      val other = if (userA == botSelfId) userB else userA
      containsBlockedTerm(relation, other, masterIds) ||
      SocialBanterGuard.isUnsafeBotRelation(userA, userB, relation, botSelfId, source, botName)
    }
  }

  def sanitizePending(
    p: SocialPendingDelta,
    masterIds: Set[Long] = Set.empty,
  ): Option[SocialPendingDelta] = {
    val name = Option(p.name).map(_.trim).getOrElse("")
    if (name.length < 2 || isBlockedAddressName(name, 0L, masterIds)) None
    else {
      val safeAliases = filterSafeAliases(p.aliases, 0L, masterIds).filter(_.length >= 2)
      val safeFacts =
        p.facts.filterNot(f => isUnsafeNamingFact(SocialKinds.Address, f, 0L, masterIds, SocialKinds.SourceAuto))
      val safeRel =
        if (containsBlockedTerm(p.relationHint, 0L, masterIds)) ""
        else p.relationHint
      if (safeFacts.isEmpty && safeRel.trim.isEmpty) None
      else Some(p.copy(aliases = safeAliases, facts = safeFacts, relationHint = safeRel))
    }
  }

  /** 给写库池兜底：即使绕过 SocialScopeGuard 直接调 pool，也绝不把违禁称呼/指令或吐槽-bot 印象/互损口吻写入档案。 */
  def guardProfileDelta(
    d: SocialProfileDelta,
    botSelfId: Long = 0L,
    masterIds: Set[Long] = defaultMasterIds(),
    botName: String = "",
  ): SocialProfileDelta = {
    val isBotSelf = botSelfId > 0L && d.qqId == botSelfId
    val safePreferred =
      if (isBotSelf) d.preferredName
      else sanitizePreferredOption(d.preferredName, d.qqId, masterIds)
    val droppedName =
      !isBotSelf && (
        (d.preferredName.exists(_.trim.nonEmpty) && safePreferred.isEmpty) ||
          d.addAliases.exists(isBlockedAddressName(_, d.qqId, masterIds))
      )
    val safeAliases =
      if (isBotSelf) filterSafeAliases(d.addAliases, d.qqId, Set.empty)
      else filterSafeAliases(d.addAliases, d.qqId, masterIds)
    val safeFacts = d.facts.filterNot { f =>
      isUnsafeNamingFact(f.kind, f.content, d.qqId, masterIds, f.source) ||
      SocialBanterGuard.isBotCriticismFact(f.kind, f.content, f.source, botName)
    }
    val safeStance = d.stance.filterNot(isUnsafeStance(_, d.qqId, masterIds, droppedName))
    d.copy(
      preferredName = safePreferred,
      addAliases = safeAliases,
      facts = safeFacts,
      stance = safeStance,
    )
  }

  def sanitizeProfileRecord(
    p: SocialProfileRecord,
    masterIds: Set[Long] = defaultMasterIds(),
  ): SocialProfileRecord = {
    val safePref = sanitizeDisplayName(p.preferredName, p.qqId, masterIds).getOrElse("")
    val safeAliases = SocialAliasCodec.encode(filterSafeAliases(SocialAliasCodec.decode(p.aliases), p.qqId, masterIds))
    val safeStance =
      if (SocialKinds.normalizeSource(p.stanceSource) == SocialKinds.SourceMaster) p.stance
      else sanitizeStance(p.stance, p.qqId, masterIds)
    p.copy(preferredName = safePref, aliases = safeAliases, stance = safeStance)
  }
}
