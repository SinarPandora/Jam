package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileRecord
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo

import java.time.ZoneOffset
import scala.util.matching.Regex

/**
 * 按需群友查询：只列 Bot 认识且在本群的人，不做全群名册常驻注入。
 */
object SocialRosterQuery {

  sealed trait Intent
  object Intent {
    case object ListKnown extends Intent
    final case class CountByKeyword(keyword: String) extends Intent
    final case class PresenceByKeyword(keyword: String) extends Intent
    /** 开放挑人：只注入本群认识人候选，不拉全员表。 */
    case object OpenPickKnown extends Intent
  }

  private val HowManyPeople: Regex =
    """(?:群里|群里的|本群|这群|这个群)(?:一共|总共|现在)?(?:有多少|有几个|多少|几个)人(?:啊|呀|呢|吗|吧|么)?""".r
  private val ListPat: Regex =
    """(?:群里|群里的|本群|这群|这个群)?(?:都有谁|有哪些人|有什么人|认识谁|认识哪些人|认识多少人|有哪些群友)""".r
  private val CountInGroupPat: Regex =
    """(?:群里|群里的|本群|这群|这个群)(?:一共|总共|现在)?(?:有几个|有多少个|有多少|几个|多少个)\s*(?:叫|是)?\s*([^\s，。！？,.!?、@]{1,16})""".r
  private val CountKnownNamedPat: Regex =
    """认识(?:几个|多少个|多少)\s*(?:叫|是)\s*([^\s，。！？,.!?、@]{1,16})""".r
  private val PresencePat: Regex =
    """([^\s，。！？,.!?、@]{1,16})\s*(?:在不在(?:群里|群|本群|这群)|还在群(?:里)?吗|在群里吗|在不在群)""".r

  /** 开放挑人必须带群域提示；裸「你最喜欢谁」不命中。 */
  private val GroupDomainHint: Regex =
    """(?:群里|群里的|本群|这群|这个群|群友)""".r
  // A 偏好极值
  private val OpenPickA: Regex =
    """(?:你)?最(?:喜欢|讨厌|烦|熟|恨|爱)(?:的)?谁""".r
  // B 属性极值 / 开放评选
  private val OpenPickB: Regex =
    """谁最[^\s，。！？,.!?]{1,8}|哪个最[^\s，。！？,.!?]{1,8}""".r
  // C 未具名强迫二选一
  private val OpenPickC: Regex =
    """只能救一个|只能选一个|二选一|选一个当|挑一个当""".r
  // D Top-N / 亲疏排序
  private val OpenPickD: Regex =
    """最熟的(?:三|四|五|几|\d+)个|最喜欢的(?:三|几|\d+)个|谁排第[一二三四五六七八九十\d]+""".r
  // E 弱纳入（宜严）
  private val OpenPickE: Regex =
    """有没有你会(?:信|相信)的人|你会跟谁吐槽""".r

  def detect(text: String): Option[Intent] = {
    val t = Option(text).map(_.trim).getOrElse("")
    if (t.isEmpty) None
    else if (HowManyPeople.findFirstIn(t).isDefined || ListPat.findFirstIn(t).isDefined) {
      Some(Intent.ListKnown)
    } else {
      CountInGroupPat
        .findFirstMatchIn(t)
        .orElse(CountKnownNamedPat.findFirstMatchIn(t))
        .flatMap(m => cleanKeyword(m.group(1)).map(Intent.CountByKeyword.apply))
        .orElse {
          PresencePat
            .findFirstMatchIn(t)
            .flatMap(m => cleanKeyword(m.group(1)).map(Intent.PresenceByKeyword.apply))
        }
        .orElse {
          if (isOpenPickKnown(t)) Some(Intent.OpenPickKnown) else None
        }
    }
  }

  private def isOpenPickKnown(t: String): Boolean =
    GroupDomainHint.findFirstIn(t).isDefined &&
      (OpenPickA.findFirstIn(t).isDefined ||
        OpenPickB.findFirstIn(t).isDefined ||
        OpenPickC.findFirstIn(t).isDefined ||
        OpenPickD.findFirstIn(t).isDefined ||
        OpenPickE.findFirstIn(t).isDefined)

  private def cleanKeyword(raw: String): Option[String] = {
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    val stripped = trimmed
      .replaceAll("""^[「『"“']""", "")
      .replaceAll("""[」』"”'的啊呀呢吗吧么]+$""", "")
      .trim
    if (stripped.isEmpty || stripped == "人" || stripped == "群友" || stripped == "个人") None
    else Some(stripped)
  }

  final case class KnownMember(
    qqId: Long,
    preferredName: String,
    aliases: List[String],
    groupCard: String,
  )

  def intersectKnownInGroup(
    profiles: Seq[SocialProfileRecord],
    members: Seq[GroupMemberInfo],
    botSelfId: Long,
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): List[KnownMember] = {
    val memberById = members.iterator.filter(_.userId > 0).map(m => m.userId -> m).toMap
    profiles.iterator
      .filter(p => p.qqId > 0 && p.qqId != botSelfId && memberById.contains(p.qqId))
      .map { p =>
        val m = memberById(p.qqId)
        val safeAliases = SocialNameGuard.filterSafeAliases(SocialAliasCodec.decode(p.aliases), p.qqId, masterIds)
        val safeGroupCard = SocialNameGuard.sanitizeDisplayName(
          Option(m.card).map(_.trim).filter(_.nonEmpty).getOrElse(m.nickname),
          p.qqId,
          masterIds,
        ).getOrElse("")
        val safePref =
          SocialNameGuard
            .sanitizeDisplayName(p.preferredName, p.qqId, masterIds)
            .orElse(SocialNameGuard.sanitizeDisplayName(m.displayName, p.qqId, masterIds))
            .orElse(safeAliases.headOption)
            .getOrElse(s"用户${p.qqId}")
        KnownMember(
          qqId = p.qqId,
          preferredName = safePref,
          aliases = safeAliases,
          groupCard = safeGroupCard,
        )
      }
      .toList
      .sortBy(_.preferredName)
  }

  /**
   * 开放挑人候选：只从来源为本群 chat 域证据的档案组装，不看成员表。
   * 展示名首选名优先，无首选名再退别名；排序按好感→熟度→最近见过。
   */
  def fromChatProfiles(
    profiles: Seq[SocialProfileRecord],
    botSelfId: Long,
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): List[KnownMember] =
    profiles.iterator
      .filter(p => p.qqId > 0 && p.qqId != botSelfId)
      .toList
      .sortBy { p =>
        val seen =
          Option(p.lastSeenAt)
            .map(t => -t.toEpochSecond(ZoneOffset.UTC))
            .getOrElse(0L)
        (-p.affinity, -p.familiarity, seen, Option(p.preferredName).map(_.trim).getOrElse(""))
      }
      .map { p =>
        val aliases = SocialNameGuard.filterSafeAliases(SocialAliasCodec.decode(p.aliases), p.qqId, masterIds)
        val preferred =
          SocialNameGuard
            .sanitizeDisplayName(p.preferredName, p.qqId, masterIds)
            .orElse(aliases.headOption.map(_.trim).filter(_.nonEmpty))
            .getOrElse(s"用户${p.qqId}")
        KnownMember(
          qqId = p.qqId,
          preferredName = preferred,
          aliases = aliases,
          groupCard = "",
        )
      }

  def format(
    intent: Intent,
    known: Seq[KnownMember],
    maxChars: Int = 360,
  ): String = {
    val disclaimer = "（只按你认识的本群群友统计，没打过照面的不算）"
    intent match {
      case Intent.ListKnown =>
        if (known.isEmpty) s"你在本群还没有记下认识的群友$disclaimer"
        else {
          val names = known.map(displayName).mkString("、")
          clip(s"你在本群认识 ${known.size} 人：$names$disclaimer", maxChars)
        }
      case Intent.CountByKeyword(keyword) =>
        val hit = known.filter(matchesKeyword(_, keyword))
        if (hit.isEmpty) s"你认识的本群群友里，没有叫「$keyword」的$disclaimer"
        else {
          val names = hit.map(displayName).mkString("、")
          clip(s"你认识的本群群友里，叫「$keyword」的有 ${hit.size} 人：$names$disclaimer", maxChars)
        }
      case Intent.PresenceByKeyword(keyword) =>
        val hit = known.filter(matchesKeyword(_, keyword))
        if (hit.isEmpty) s"你认识的本群群友里，暂时没对上「$keyword」$disclaimer"
        else {
          val names = hit.map(displayName).mkString("、")
          clip(s"有：你认识的本群群友里对得上「$keyword」的是 $names$disclaimer", maxChars)
        }
      case Intent.OpenPickKnown =>
        if (known.isEmpty) "本群还没记下几个"
        else {
          val names = known.map(_.preferredName).map(_.trim).filter(_.nonEmpty).mkString("、")
          clip(s"本群认识人候选（开放挑选优先从这里点名）：$names", maxChars)
        }
    }
  }

  private def displayName(m: KnownMember): String = {
    val extras =
      (m.aliases ++ Option(m.groupCard).filter(_.nonEmpty).toList)
        .map(_.trim)
        .filter(n => n.nonEmpty && !n.equalsIgnoreCase(m.preferredName))
        .distinct
        .take(2)
    if (extras.isEmpty) m.preferredName
    else s"${m.preferredName}（${extras.mkString("/")}）"
  }

  private def matchesKeyword(m: KnownMember, keyword: String): Boolean = {
    val k = Option(keyword).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if (k.isEmpty) false
    else {
      val pool =
        (m.preferredName :: m.groupCard :: m.aliases).map(_.trim).filter(_.nonEmpty)
      pool.exists(_.contains(k))
    }
  }

  private def clip(raw: String, max: Int): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.length <= max) t else t.take(max).trim + "…"
  }
}
