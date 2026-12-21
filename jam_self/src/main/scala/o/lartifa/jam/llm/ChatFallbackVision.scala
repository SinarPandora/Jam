package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.ChatMessage

/**
 * 看图槽位 / 跟图 / 归因：从 ChatFallbackService companion 外移的纯工具。
 */
object ChatFallbackVision {

  /** 看图用的一条正文及其说话人（首选名优先）。 */
  final case class VisionImageLine(speaker: String, text: String)

  /**
   * 看图取哪些正文：有明确引用时只看本轮（展开后含引用里的图）；
   * 否则当前这句优先，再带最近历史（上一条是图、这一条是字也能看图）。
   * 文字历史始终另带，不在这里砍。
   */
  def visionImageLines(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentSpeaker: String,
    currentText: String,
    history: Seq[VisionImageLine],
  ): List[VisionImageLine] =
    if (!visionOn) Nil
    else if (replyScoped) List(VisionImageLine(currentSpeaker, currentText))
    else VisionImageLine(currentSpeaker, currentText) :: history.toList

  /** 兼容旧调用：不带说话人时只返回正文列表。 */
  def visionImageTexts(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentText: String,
    historyMessages: Seq[String],
  ): List[String] =
    visionImageLines(
      visionOn = visionOn,
      replyScoped = replyScoped,
      currentSpeaker = "",
      currentText = currentText,
      history = historyMessages.map(VisionImageLine("", _)),
    ).map(_.text)

  /**
   * 与送给模型的图片顺序一致的归属清单。
   * 无有效说话人时返回空串（调用方不应裸送无归属的图）。
   */
  def formatVisionAttribution(speakers: Seq[String]): String = {
    val named =
      speakers.iterator
        .map(s => Option(s).map(_.trim).getOrElse(""))
        .filter(_.nonEmpty)
        .toList
    if (named.isEmpty) ""
    else {
      val body =
        named.zipWithIndex
          .map { case (who, i) => s"${i + 1}. ${who}发的图" }
          .mkString("\n")
      s"附图归属（与下方图片顺序一致）：\n$body"
    }
  }

  private val ImageFollowupCue =
    """(图|照片|截图|画|表情|梗|段子|这啥|啥玩意|什么东西|哪来的|评价|锐评|P的|p的|AI生成)""".r

  private val ShortReactionWords =
    Set("草", "？", "?", "！", "!", "卧槽", "我靠", "笑死", "牛", "牛逼", "真假", "好野", "离谱", "好怪", "哈哈", "哈哈哈", "666", "6", "啊？")

  /** 去掉候选线总结里的「说话人：」前缀并取最后一句，供跟评判别。 */
  def stripTurnSpeakerPrefix(turn: String): String = {
    val raw = Option(turn).getOrElse("").trim
    val body = raw.replaceFirst("""^[^：\n]{1,40}：\s*""", "")
    val idx = body.lastIndexOf(" / ")
    if (idx >= 0) body.substring(idx + 3).trim else body.trim
  }

  /**
   * 为多线插空选出有资格进视觉的图片 messageId：
   * 1. 获批线内由最后说话人自己发过的图（含其在最近 5 条历史里刚发的图，防拆线丢图）；
   * 2. 若获批线末尾在追问/跟评上一张图（去掉说话人前缀后判定），或最新线本身紧贴刚发的图，带入最近 4 条内紧邻的那批图。
   */
  def collectApprovedPhotoIds(
    approved: Seq[ReplyBudgetEnforcer.ApprovedLine],
    historyNewestFirst: Seq[MessageRecord],
  ): Set[Long] = {
    val recent5 = historyNewestFirst.take(5)
    val recent4 = historyNewestFirst.take(4)
    val latestIsPhoto =
      historyNewestFirst.headOption.exists(r =>
        ChatCurrentImages.containsNormalPhoto(Option(r.message).getOrElse("")),
      )
    val recentPhotoBurstIds: List[Long] = {
      val firstPhotoIdx = recent4.indexWhere(r =>
        ChatCurrentImages.containsNormalPhoto(Option(r.message).getOrElse("")),
      )
      if (firstPhotoIdx < 0) Nil
      else {
        val photoSender = recent4(firstPhotoIdx).senderId
        recent4
          .drop(firstPhotoIdx)
          .takeWhile(r =>
            r.senderId == photoSender &&
              ChatCurrentImages.containsNormalPhoto(Option(r.message).getOrElse("")),
          )
          .map(_.messageId)
          .toList
      }
    }
    approved.iterator.flatMap { item =>
      val line = item.line
      val lastTurnPlain = line.turns.lastOption.map(stripTurnSpeakerPrefix).getOrElse("")
      val linePhotoFollowup = looksLikeImageFollowup(lastTurnPlain)
      val ownRecentIds =
        recent5.iterator
          .filter(r =>
            r.senderId == line.lastSenderId &&
              ChatCurrentImages.containsNormalPhoto(Option(r.message).getOrElse("")),
          )
          .map(_.messageId)
          .toList
      val inLineOwnIds =
        if (linePhotoFollowup) line.messageIds
        else {
          val byLast =
            historyNewestFirst.iterator
              .filter(r => line.messageIds.contains(r.messageId) && r.senderId == line.lastSenderId)
              .map(_.messageId)
              .toList
          if (byLast.nonEmpty) byLast else Nil
        }
      val burstIds =
        if (linePhotoFollowup || (line.isLatest && latestIsPhoto)) recentPhotoBurstIds
        else Nil
      inLineOwnIds ++ ownRecentIds ++ burstIds
    }.filter(_ > 0L).toSet
  }

  /** 当前无图无引用时，这句是否像在直接跟评/追问上一张图。 */
  def looksLikeImageFollowup(text: String): Boolean = {
    val clean =
      Option(text)
        .getOrElse("")
        .replaceAll("""\[CQ:[^\]]+\]""", "")
        .replaceAll("""@\S+""", "")
        .trim
    if (clean.isEmpty) false
    else if (ImageFollowupCue.findFirstIn(clean).isDefined) true
    else {
      val compact = clean.replaceAll("""[\s，,。.~～!！?？]+""", "")
      ShortReactionWords.contains(clean) || (compact.nonEmpty && compact.length <= 5)
    }
  }

  /**
   * 决定哪些对话编号里的图片真正送去视觉看图（保留当前优先、同人连发；
   * 别人发的旧图只在明确引用、获批同线或紧邻评图时带入，避免接他人话头时串台）。
   */
  def selectVisionSlots(
    visionOn: Boolean,
    replyScoped: Boolean,
    currentSenderId: Long,
    currentPlainText: String,
    slots: Seq[ChatCurrentImages.PhotoSlot],
    historyNewestFirst: Seq[MessageRecord],
    approvedMessageIds: Option[Set[Long]] = None,
  ): List[ChatCurrentImages.PhotoSlot] = {
    if (!visionOn || slots.isEmpty) Nil
    else {
      val currentSlots = slots.filter(_.isCurrent).toList
      val currentQuotedSlots = slots.filter(_.isCurrentQuote).toList
      if (replyScoped) {
        val scoped = currentSlots ++ currentQuotedSlots
        // 引用触发但当前句和引用里都没有普通图时，只补同一人最近 4 条里刚发的图
        if (scoped.nonEmpty) scoped
        else {
          val slotsByMsgId =
            slots.filter(s => !s.isCurrent && !s.isQuoted && s.messageId > 0L).groupBy(_.messageId)
          historyNewestFirst
            .take(4)
            .filter(_.senderId == currentSenderId)
            .flatMap(r => slotsByMsgId.getOrElse(r.messageId, Nil))
            .toList
        }
      } else {
        val slotsByMsgId =
          slots.filter(s => !s.isCurrent && !s.isQuoted && s.messageId > 0L).groupBy(_.messageId)
        if (currentSlots.nonEmpty) {
          val sameSenderBurstIds =
            historyNewestFirst
              .take(4)
              .takeWhile(_.senderId == currentSenderId)
              .map(_.messageId)
          val burstSlots = sameSenderBurstIds.flatMap(id => slotsByMsgId.getOrElse(id, Nil)).toList
          currentSlots ++ burstSlots
        } else {
          val orderedHistorySlots =
            historyNewestFirst.iterator
              .flatMap(r => slotsByMsgId.getOrElse(r.messageId, Nil))
              .toList
          approvedMessageIds match {
            case Some(allowedIds) =>
              orderedHistorySlots.filter(s => allowedIds.contains(s.messageId))
            case None =>
              val sameSenderRecent =
                historyNewestFirst.take(5).filter(_.senderId == currentSenderId).map(_.messageId).toSet
              val recentOther = historyNewestFirst.take(3).map(_.messageId).toSet
              val latestIsPhoto =
                historyNewestFirst.headOption.exists(r =>
                  ChatCurrentImages.containsNormalPhoto(Option(r.message).getOrElse("")),
                )
              val followup = looksLikeImageFollowup(currentPlainText)
              orderedHistorySlots.filter { s =>
                sameSenderRecent.contains(s.messageId) ||
                (recentOther.contains(s.messageId) && (followup || latestIsPhoto))
              }
          }
        }
      }
    }
  }

  /**
   * 生成与下载结果解耦的「附图归属」清单：即使图链 400 下载失败，也写明编号对应的发图人。
   */
  def formatVisionSlotAttribution(
    allSlots: Seq[ChatCurrentImages.PhotoSlot],
    downloadedSlotIndices: Set[Int],
  ): String = {
    val named = allSlots.filter(_.speaker.trim.nonEmpty)
    if (named.isEmpty) ""
    else {
      val body = named.map { s =>
        val status =
          if (downloadedSlotIndices.contains(s.index)) s"已附在下方附图#${s.index}"
          else "未附视觉图，仅在对话中出现"
        s"${s.index}. [图片#${s.index}] 是「${s.speaker.trim}」发的图（$status）"
      }.mkString("\n")
      s"附图归属（请严格按编号对应，不要把别人发的图说成当前说话人发的）：\n$body"
    }
  }

  def toLabeledImages(images: List[ChatCurrentImages.VisionImage]): List[OpenAiChatClient.LabeledImage] =
    images.map { img =>
      val who = img.speaker.trim
      val label =
        if (img.slotIndex > 0 && who.nonEmpty) s"【附图#${img.slotIndex}｜发送人：$who】"
        else if (who.nonEmpty) s"【发送人：$who】"
        else ""
      OpenAiChatClient.LabeledImage(img.dataUrl, label)
    }

  /** 拼看图来源行：当前句 + 历史，说话人标签与闲聊行一致（首选名优先）。 */
  def visionImageLinesForTurn(
    visionOn: Boolean,
    replyScoped: Boolean,
    event: ChatMessage,
    currentText: String,
    history: Seq[MessageRecord],
    preferredNamesByQQ: Map[Long, String],
  ): List[VisionImageLine] = {
    val currentSpeaker =
      ChatPromptBuilder.speakerOf(
        event,
        event.selfId,
        preferredNamesByQQ.getOrElse(event.senderId, ""),
      )
    val historyLines =
      history.iterator.map { r =>
        VisionImageLine(
          ChatPromptBuilder.speakerLabel(
            r.senderId,
            event.selfId,
            Option(r.senderName).getOrElse(""),
            preferredNamesByQQ.getOrElse(r.senderId, ""),
          ),
          Option(r.message).getOrElse(""),
        )
      }.toSeq
    visionImageLines(
      visionOn = visionOn,
      replyScoped = replyScoped,
      currentSpeaker = currentSpeaker,
      currentText = currentText,
      history = historyLines,
    )
  }
}
