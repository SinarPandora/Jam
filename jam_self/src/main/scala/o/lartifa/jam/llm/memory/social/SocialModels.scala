package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{
  ChatTopicCardRecord,
  SocialPendingProfileRecord,
  SocialProfileFactRecord,
  SocialProfileRecord,
  SocialRelationRecord,
}

/** topic_card.social 配置（安全默认值）。 */
final case class SocialSettings(
  enabled: Boolean = true,
  maxPromptChars: Int = 400,
  maxMentionedPeople: Int = 3,
  maxRelations: Int = 3,
  relationMinEvidence: Int = 2,
  maxFamiliarityStep: Int = 8,
  maxAffinityStep: Int = 10,
  suppressTtlDays: Int = 30,
  aliasMatchTopN: Int = 200,
  topicFallbackCards: Int = 2,
  pendingTtlDays: Int = 30,
  groupMemberCacheTtlMs: Long = 600_000L,
  /** 夜间按桶调模型精简记忆的最低自动条数阈值 */
  consolidateMinFacts: Int = 4,
  /** 各类型自动事实闲置过期天数（只删 impression，其余降入 cold） */
  impressionIdleDays: Int = 7,
  preferenceIdleDays: Int = 21,
  meritIdleDays: Int = 60,
  addressIdleDays: Int = 90,
  /** 自动关系边闲置过期天数；强印证(>=3)放宽到 strongRelationIdleDays */
  relationIdleDays: Int = 30,
  strongRelationIdleDays: Int = 90,
  /** 每个 (qq, 作用域桶) 最多保留的活跃 auto 事实条数 */
  maxFactsPerBucket: Int = 10,
  /** 每人最多保留的外号数量（含首选称呼） */
  maxAliasesPerPerson: Int = 8,
  /** 开口前每人最多唤醒的冷档案条数 */
  coldWakeupMaxPerPerson: Int = 2,
  /** 冷档案被连续唤醒达到此次数后升回热层 */
  reheatConfirmThreshold: Int = 2,
)

sealed trait FamiliarityTier

object FamiliarityTier {
  case object Stranger extends FamiliarityTier
  case object Acquaintance extends FamiliarityTier
  case object Familiar extends FamiliarityTier
  case object Close extends FamiliarityTier

  def fromScore(score: Int): FamiliarityTier = {
    val s = math.max(0, math.min(100, score))
    if (s >= 75) Close
    else if (s >= 45) Familiar
    else if (s >= 20) Acquaintance
    else Stranger
  }

  def label(tier: FamiliarityTier): String =
    tier match {
      case Close         => "老熟人"
      case Familiar      => "熟人"
      case Acquaintance  => "眼熟"
      case Stranger      => "陌生"
    }
}

final case class SocialFactDraft(
  qqId: Long,
  kind: String,
  content: String,
  source: String = "auto",
  suppress: Boolean = false,
  /** 模型标记或代码强制：仅限来源会话可见 */
  privateToChat: Boolean = false,
  scope: String = SocialKinds.ScopeGlobal,
  sourceChat: String = "",
)

final case class SocialProfileDelta(
  qqId: Long,
  preferredName: Option[String] = None,
  addAliases: List[String] = Nil,
  /** 明确纠偏时要删掉的误记外号 / 误导性群名片 */
  removeAliases: List[String] = Nil,
  familiarityDelta: Int = 0,
  affinityDelta: Int = 0,
  stance: Option[String] = None,
  facts: List[SocialFactDraft] = Nil,
  /** 当前对话已明确推翻/过时的旧 auto 事实关键词（直接删除，不写入 suppressed） */
  retireFacts: List[String] = Nil,
)

final case class SocialRelationDelta(
  userA: Long,
  userB: Long,
  relation: String,
  source: String = "auto",
  scope: String = SocialKinds.ScopeChat,
  sourceChat: String = "",
)

final case class SocialPendingDelta(
  name: String,
  aliases: List[String] = Nil,
  facts: List[String] = Nil,
  introducerQQ: Long = 0L,
  relationHint: String = "",
)

final case class SocialDelta(
  profiles: List[SocialProfileDelta] = Nil,
  relations: List[SocialRelationDelta] = Nil,
  pendingPeople: List[SocialPendingDelta] = Nil,
)

final case class SocialPersonSeat(
  profile: SocialProfileRecord,
  facts: List[SocialProfileFactRecord],
  isCurrentSpeaker: Boolean,
  /** 本轮点名句式命中的外号，座位图优先写出「也叫」 */
  highlightedAliases: List[String] = Nil,
  /** 仍在抑制期内的称呼，座位图「也叫」不得再写出 */
  suppressedAliases: List[String] = Nil,
  /** 仅在求夸 / 问评价模式亮出的个人亮点与长处（平时静默） */
  merits: List[SocialProfileFactRecord] = Nil,
)

final case class SocialSeatContext(
  speaker: Option[SocialPersonSeat] = None,
  others: List[SocialPersonSeat] = Nil,
  relations: List[SocialRelationRecord] = Nil,
  topicFallback: List[ChatTopicCardRecord] = Nil,
  pendingMentions: List[SocialPendingProfileRecord] = Nil,
  extraNamesByQQ: Map[Long, String] = Map.empty,
  /** 机器人自己的可见事实（群聊补充的经历） */
  selfFacts: List[SocialProfileFactRecord] = Nil,
  /** 大家给机器人起的外号 */
  selfAliases: List[String] = Nil,
  /** 与在场人相关的自我关系边 */
  selfRelations: List[SocialRelationRecord] = Nil,
  /** 群成员按需查询结果（只含 Bot 认识的本群成员） */
  rosterHint: Option[String] = None,
  /** 本轮是否在求夸或问某人评价（临时亮出亮点，放开别翻旧账限制） */
  praiseMode: Boolean = false,
  /** 仅主人本人允许保留「主人」称呼；测试可空 */
  masterIds: Set[Long] = Set.empty,
)

/** 座位图正文 + 对话行可用的首选称呼（有首选名时盖过群名片）+ 可选提示头覆盖。 */
final case class SocialSeatPrompt(
  body: Option[String] = None,
  preferredNamesByQQ: Map[Long, String] = Map.empty,
  headerOverride: Option[String] = None,
)

object SocialKinds {
  val Address: String = "address"
  val Preference: String = "preference"
  val Impression: String = "impression"
  val Merit: String = "merit"
  val SourceAuto: String = "auto"
  val SourceMaster: String = "master"
  val StatusActive: String = "active"
  val StatusSuppressed: String = "suppressed"
  val PendingStatusPending: String = "pending"

  /** 存于 social_profile_facts 的内部标记：表示主人已通过命令锁定该人的首选称呼。 */
  val MasterNameLockPrefix: String = "首选称呼锁定:"
  val PendingStatusClaimed: String = "claimed"
  val PendingStatusExpired: String = "expired"
  val ScopeGlobal: String = "global"
  val ScopeChat: String = "chat"
  val TierHot: String = "hot"
  val TierCold: String = "cold"

  def normalizeKind(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case Address | "称呼" | "关系"                 => Address
      case Impression | "评价" | "印象"             => Impression
      case Merit | "亮点" | "长处" | "优点" | "擅长" => Merit
      case _                                         => Preference
    }

  def normalizeSource(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case SourceMaster | "主人" | "手动" => SourceMaster
      case _                              => SourceAuto
    }

  def normalizeScope(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case ScopeGlobal | "全局" | "跨群" => ScopeGlobal
      case _                             => ScopeChat
    }

  def normalizeTier(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case TierCold | "冷" | "冷档案" => TierCold
      case _                          => TierHot
    }

  def isHot(tier: String): Boolean = normalizeTier(tier) == TierHot

  def isCold(tier: String): Boolean = normalizeTier(tier) == TierCold

  def scopeLabel(scope: String): String =
    if (normalizeScope(scope) == ScopeGlobal) "全局" else "仅本群"
}

object SocialAliasCodec {
  private val Sep = "\n"

  def encode(names: Iterable[String]): String =
    names.iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList
      .distinct
      .mkString(Sep)

  def decode(raw: String): List[String] =
    Option(raw)
      .getOrElse("")
      .split(Array('\n', ',', '，', '、', '|'))
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList
      .distinct

  def merge(existing: String, observed: Iterable[String]): String =
    encode(decode(existing) ++ observed)

  /** 从外号串里去掉指定词（大小写不敏感、去空白后精确匹配）。 */
  def without(existing: String, remove: Iterable[String]): String = {
    val drop = remove.iterator.map(_.trim).filter(_.nonEmpty).map(_.toLowerCase).toSet
    if (drop.isEmpty) existing
    else encode(decode(existing).filterNot(n => drop.contains(n.trim.toLowerCase)))
  }

  /**
   * 与 [[o.lartifa.jam.pool.SocialMemoryPool.isAliasSuppressed]] 同规则：
   * 精确相等，或新名包含被禁词（避免只禁「神父」却留着整句名片）。
   */
  def matchesSuppression(alias: String, suppressedTerms: Iterable[String]): Boolean = {
    val needle = Option(alias).map(_.trim).filter(_.nonEmpty).map(_.toLowerCase).getOrElse("")
    if (needle.isEmpty) false
    else
      suppressedTerms.exists { t =>
        val n = Option(t).map(_.trim).filter(_.nonEmpty).map(_.toLowerCase).getOrElse("")
        n.nonEmpty && (n == needle || needle.contains(n))
      }
  }

  /** 去掉仍在抑制期内的外号（含「新名包含被禁词」）。 */
  def filterNotSuppressed(existing: String, suppressedTerms: Iterable[String]): String = {
    val terms = suppressedTerms.iterator.map(_.trim).filter(_.nonEmpty).toList
    if (terms.isEmpty) existing
    else encode(decode(existing).filterNot(matchesSuppression(_, terms)))
  }

  /** 截断过长的外号列表：保留首选称呼与最近出现的若干个外号。 */
  def cap(raw: String, preferredName: String, maxAliases: Int): String = {
    val items = decode(raw)
    if (maxAliases <= 0 || items.size <= maxAliases) encode(items)
    else {
      val pref = Option(preferredName).map(_.trim).filter(_.nonEmpty)
      val head = pref.flatMap(p => items.find(_.equalsIgnoreCase(p))).toList
      val restLimit = math.max(0, maxAliases - head.size)
      val rest =
        items
          .filterNot(x => head.exists(_.equalsIgnoreCase(x)))
          .takeRight(restLimit)
      encode(head ++ rest)
    }
  }
}

/**
 * 外号归 aliases、记忆归 facts：识别「只在说外号」的事实，避免把称呼清单写进印象。
 */
object SocialAliasFactRules {

  // 被群友叫色魔的玩梗外号 / 外号是色魔 / 色魔是玩梗外号
  // 用非贪婪捕获，避免把「的玩梗」吃进外号；不匹配「叫我九零九」这类无「外号」二字的称呼偏好
  private val PureNicknameFact: scala.util.matching.Regex =
    """(?iu)^(?:被(?:群友|人|大家))?叫[作成为]?[「『"“]?(.+?)[」』"”]?(?:的玩梗外号|的外号|外号)$""".r
  private val NicknameIsAlias: scala.util.matching.Regex =
    """(?iu)^(?:外号(?:是|叫)|叫作|称作)[「『"“]?([^」』"”\s，。；;]{1,20})[」』"”]?$""".r
  private val AliasIsNickname: scala.util.matching.Regex =
    """(?iu)^[「『"“]?([^」』"”\s，。；;]{1,20})[」』"”]?(?:是|为)(?:玩梗)?外号$""".r

  /** 纯外号陈述：应进 aliases，不进印象。 */
  def isNicknameOnlyFact(content: String): Boolean =
    extractNicknameFromFact(content).isDefined

  def extractNicknameFromFact(content: String): Option[String] = {
    val t = Option(content).map(_.trim).getOrElse("")
    if (t.isEmpty) None
    else
      PureNicknameFact
        .findFirstMatchIn(t)
        .orElse(NicknameIsAlias.findFirstMatchIn(t))
        .orElse(AliasIsNickname.findFirstMatchIn(t))
        .map(_.group(1).trim)
        .filter(_.nonEmpty)
  }

  /**
   * 删外号时：事实正文含该外号，且明显在讲称呼/外号，则一并抑制。
   * 保留「可称呼为 A、B；某某词只在叫名字时指他」这类用法规则。
   */
  def isNicknameRelatedFact(content: String, alias: String): Boolean = {
    val a = Option(alias).map(_.trim).filter(_.nonEmpty).getOrElse("")
    val c = Option(content).map(_.trim).getOrElse("")
    if (a.isEmpty || c.isEmpty || !c.contains(a)) false
    else if (isNicknameOnlyFact(c)) true
    else {
      val looksLikeNaming =
        c.contains("外号") || c.contains("称呼") || c.contains("可称呼") ||
          c.contains("被叫") || c.contains(s"叫$a") || c.contains(s"叫「$a」") ||
          c.contains(s"叫『$a』")
      val looksLikeUsageRule =
        c.contains("语境") || c.contains("只在") || c.contains("普通词") ||
          c.contains("词义") || c.contains("讨论") || c.contains("；") || c.contains(";")
      looksLikeNaming && !looksLikeUsageRule
    }
  }

  /**
   * 把纯外号事实拆成「应写入的外号」与「真正该留的记忆事实」。
   */
  def partitionFacts(facts: List[SocialFactDraft]): (List[String], List[SocialFactDraft]) = {
    val aliases = List.newBuilder[String]
    val kept = List.newBuilder[SocialFactDraft]
    facts.foreach { f =>
      extractNicknameFromFact(f.content) match {
        case Some(name) => aliases += name
        case None       => kept += f
      }
    }
    (aliases.result().distinct, kept.result())
  }
}
