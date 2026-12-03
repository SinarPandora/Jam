package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{MessageRecord, SocialProfileRecord}
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.ChatMessage

import scala.collection.mutable
import scala.util.matching.Regex

/**
 * 从本轮消息与近景历史解析「在场人物」QQ 号（排除 Bot 自身）。
 */
object SocialParticipantResolver {

  private val AtQq: Regex = """\[CQ:at,(?:[^\[\]]*?,)?qq=(\d+)[^\]]*\]""".r

  final case class ResolvedPeople(
    speakerId: Long,
    relatedIds: List[Long],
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

    def add(id: Long): Unit =
      if (id > 0 && id != botId && id != speaker) ordered.add(id)

    // 1) @ 与引用：同时扫描原始消息与展开后文本，避免 expandReplies 替换掉 CQ:reply 后丢掉原发言人
    val cqSources =
      List(Option(event.message), Option(event.rawMessage), Option(currentText)).flatten
        .filter(_.nonEmpty)
        .distinct
    cqSources.foreach { src =>
      AtQq.findAllMatchIn(src).foreach { m =>
        m.group(1).toLongOption.foreach(add)
      }
    }
    val replyIds = cqSources.flatMap(ReplyExpand.extractIds).toSet
    history.foreach { r =>
      if (replyIds.contains(r.messageId)) add(r.senderId)
    }

    // 2) 外号 / 首选称呼命中正文与近 3 条历史
    val texts =
      (Option(currentText).getOrElse("") :: history.take(3).map(r => Option(r.message).getOrElse("")).toList)
        .map(_.trim)
        .filter(_.nonEmpty)
    val aliasHits = matchAliases(texts, profiles, botId, speaker)
    aliasHits.foreach(add)

    // 3) 近 4 条历史活跃说话人补位
    history.take(4).foreach(r => add(r.senderId))

    ResolvedPeople(speakerId = speaker, relatedIds = ordered.iterator.take(maxN).toList)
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
}
