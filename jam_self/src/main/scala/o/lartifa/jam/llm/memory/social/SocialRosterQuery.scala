package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileRecord
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo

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
    }
  }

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
  ): List[KnownMember] = {
    val memberById = members.iterator.filter(_.userId > 0).map(m => m.userId -> m).toMap
    profiles.iterator
      .filter(p => p.qqId > 0 && p.qqId != botSelfId && memberById.contains(p.qqId))
      .map { p =>
        val m = memberById(p.qqId)
        KnownMember(
          qqId = p.qqId,
          preferredName =
            Option(p.preferredName).map(_.trim).filter(_.nonEmpty).getOrElse(m.displayName),
          aliases = SocialAliasCodec.decode(p.aliases),
          groupCard = Option(m.card).map(_.trim).filter(_.nonEmpty).getOrElse(m.nickname),
        )
      }
      .toList
      .sortBy(_.preferredName)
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
