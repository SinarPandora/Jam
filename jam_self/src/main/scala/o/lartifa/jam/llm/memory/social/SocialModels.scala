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
  familiarityDelta: Int = 0,
  affinityDelta: Int = 0,
  stance: Option[String] = None,
  facts: List[SocialFactDraft] = Nil,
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
  introducerQq: Long = 0L,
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
)

final case class SocialSeatContext(
  speaker: Option[SocialPersonSeat] = None,
  others: List[SocialPersonSeat] = Nil,
  relations: List[SocialRelationRecord] = Nil,
  topicFallback: List[ChatTopicCardRecord] = Nil,
  pendingMentions: List[SocialPendingProfileRecord] = Nil,
  extraNamesByQq: Map[Long, String] = Map.empty,
)

object SocialKinds {
  val Address: String = "address"
  val Preference: String = "preference"
  val Impression: String = "impression"
  val SourceAuto: String = "auto"
  val SourceMaster: String = "master"
  val StatusActive: String = "active"
  val StatusSuppressed: String = "suppressed"
  val PendingStatusPending: String = "pending"
  val PendingStatusClaimed: String = "claimed"
  val PendingStatusExpired: String = "expired"
  val ScopeGlobal: String = "global"
  val ScopeChat: String = "chat"

  def normalizeKind(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case Address | "称呼" | "关系"     => Address
      case Impression | "评价" | "印象" => Impression
      case _                             => Preference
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
}
