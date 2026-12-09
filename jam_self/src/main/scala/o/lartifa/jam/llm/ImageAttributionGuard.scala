package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.ChatMessage

import java.util.regex.Pattern
import scala.collection.mutable

/**
 * 发送前最后一道防线：近窗有他人发的图片时，检查模型回复是否把「没发图的人」说成发图人
 * （如「习子上班摸鱼发这玩意儿」「葱葱这奶奶段子」）。
 */
object ImageAttributionGuard {

  private val LeadBoundary = """(?:^|[\s，,。！？!?\n「"'（(])"""
  private val ImageNoun = """(?:图|照片|截图|玩意|玩意儿|梗图|段子|表情包)"""
  private val SendVerb = """(?:发|晒|贴|丢|甩|传)"""

  /**
   * 汇总本轮「真实发了普通图的人名集合」与「近窗在场但没发图的人名集合」。
   * 对同一 QQ 会同时收进首选名与历史群名片，避免某人发了图却因别名不同被误拦。
   */
  def collectSpeakerSets(
    history: Seq[MessageRecord],
    current: ChatMessage,
    botSelfId: Long,
    preferredNamesByQQ: Map[Long, String],
    photoSlots: Seq[ChatCurrentImages.PhotoSlot],
  ): (Set[String], Set[String]) = {
    val namesByQQ = mutable.Map.empty[Long, mutable.Set[String]]

    def addName(qq: Long, rawName: String): Unit = {
      val n = Option(rawName).map(_.trim).getOrElse("")
      if (qq > 0L && qq != botSelfId && n.nonEmpty && n != "你" && n != "有人" && n != qq.toString) {
        namesByQQ.getOrElseUpdate(qq, mutable.Set.empty) += n
      }
    }

    history.foreach { r =>
      if (r.senderId != botSelfId) {
        addName(r.senderId, preferredNamesByQQ.getOrElse(r.senderId, ""))
        addName(r.senderId, Option(r.senderName).getOrElse(""))
        addName(
          r.senderId,
          ChatPromptBuilder.speakerLabel(
            r.senderId,
            botSelfId,
            Option(r.senderName).getOrElse(""),
            preferredNamesByQQ.getOrElse(r.senderId, ""),
          ),
        )
      }
    }

    if (current.senderId != botSelfId) {
      addName(current.senderId, preferredNamesByQQ.getOrElse(current.senderId, ""))
      addName(current.senderId, current.sender.card.getOrElse(""))
      addName(current.senderId, current.sender.nickname.getOrElse(""))
      addName(
        current.senderId,
        ChatPromptBuilder.speakerOf(current, botSelfId, preferredNamesByQQ.getOrElse(current.senderId, "")),
      )
    }

    val photoQQIds = photoSlots.iterator.map(_.senderId).filter(_ > 0L).toSet
    val photoSenders = mutable.Set.empty[String]
    photoSlots.foreach { slot =>
      val who = slot.speaker.trim
      if (who.nonEmpty && who != "你") photoSenders += who
      if (slot.senderId > 0L) {
        namesByQQ.get(slot.senderId).foreach(photoSenders ++= _)
      }
    }

    val nonPhotoSpeakers = mutable.Set.empty[String]
    namesByQQ.foreach { case (qq, names) =>
      if (!photoQQIds.contains(qq)) {
        names.foreach { n =>
          if (!photoSenders.contains(n)) nonPhotoSpeakers += n
        }
      }
    }
    (photoSenders.toSet, nonPhotoSpeakers.toSet)
  }

  /** 若回复把未发图的人 `who` 明确说成发图人，返回被误指的人名。 */
  def findMisattributedSpeaker(
    replyText: String,
    photoSenders: Set[String],
    nonPhotoSpeakers: Set[String],
  ): Option[String] = {
    val text = Option(replyText).map(_.trim).getOrElse("")
    if (text.isEmpty || photoSenders.isEmpty || nonPhotoSpeakers.isEmpty) None
    else {
      val cleanPhoto = photoSenders.map(_.trim).filter(_.nonEmpty)
      val candidates =
        nonPhotoSpeakers.iterator
          .map(_.trim)
          .filter(n => n.nonEmpty && n != "你" && !cleanPhoto.contains(n))
          .toList
          .sortBy(n => (-n.length, n))
      candidates.find(who => matchesFalseAttribution(text, who))
    }
  }

  private def matchesFalseAttribution(text: String, who: String): Boolean = {
    val q = Pattern.quote(who)
    val patterns =
      if (who.length == 1)
        List(
          s"$LeadBoundary$q(?:你)?(?:刚才|刚刚|上班摸鱼|摸鱼|还)?$SendVerb(?:了)?(?:这|那)?(?:张|个)?$ImageNoun",
          s"$LeadBoundary${q}你这(?:张|个)?(?:图|照片|截图|段子|梗图)",
          s"(?:这|那)(?:张|个)?(?:图|照片|截图|段子)(?:是|乃)$q$SendVerb",
        )
      else
        List(
          s"$q(?:[^，。！？\\n]{0,8})$SendVerb(?:了)?(?:这|那)?(?:张|个)?$ImageNoun",
          s"$q(?:你|这|那)(?:张|个)?(?:图|照片|截图)",
          s"$q(?:这|那)(?:个)?(?:[^，。！？\\n]{0,4})(?:段子|梗图|图)",
          s"(?:这|那)(?:张|个)?(?:图|照片|截图|段子)(?:是|乃)$q(?:$SendVerb|写的|画的)?",
        )
    patterns.exists(p => Pattern.compile(p).matcher(text).find())
  }
}
