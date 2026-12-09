package o.lartifa.jam.llm

import o.lartifa.jam.onebot.cq.ReplyExpand

import scala.collection.mutable

/**
 * 纯规则候选话题整理器：
 * 从最近未接话的群聊消息里，按引用链、同人连发与紧邻接茬拆出最多 maxLines 条候选线，
 * 供接话裁判按线给出「深追 / 点一下 / 不回」。
 */
object TopicLineGrouper {

  final case class LineMessage(
    messageId: Long,
    senderId: Long,
    senderName: String,
    rawText: String,
    expandedText: String,
    timestampMs: Long,
    isBot: Boolean = false,
    quotedBot: Boolean = false,
  )

  final case class CandidateLine(
    id: String,
    lastMessageId: Long,
    lastSenderId: Long,
    speakers: List[String],
    turns: List[String],
    isLatest: Boolean,
    mentionsOrQuotesBot: Boolean,
    hasQuestion: Boolean,
    turnCount: Int,
    lastAtMs: Long,
    messageIds: List[Long] = Nil,
    senderIds: Set[Long] = Set.empty,
  ) {
    def summaryLine: String =
      turns.mkString(" / ")
  }

  private val WaterWords: Set[String] = Set(
    "草", "6", "66", "666", "？", "?", "！", "!", "。", "…", "...",
    "哈哈", "哈哈哈", "哈哈哈哈", "嗯", "嗯嗯", "哦", "好", "ok", "OK", "Ok", "www",
  )

  private val StopWords: Set[String] = Set(
    "这个", "那个", "怎么", "什么", "一下", "一个", "还是", "就是", "真的",
    "哈哈", "哈哈哈", "感觉", "觉得", "可以", "然后", "应该", "已经", "有点",
    "不过", "但是", "所以", "因为", "如果", "其实", "你们", "我们", "他们",
  )

  private val QuestionHints: List[String] = List(
    "?", "？", "怎么", "为什么", "为啥", "啥", "多少", "吗", "呢", "哪里", "哪个", "谁", "几",
  )

  private final class MutableCluster(first: LineMessage, firstTokens: Set[String]) {
    val msgs: mutable.ArrayBuffer[LineMessage] = mutable.ArrayBuffer(first)
    val msgIds: mutable.Set[Long] =
      if (first.messageId > 0L) mutable.Set(first.messageId) else mutable.Set.empty[Long]
    val senderIds: mutable.Set[Long] =
      if (first.senderId > 0L) mutable.Set(first.senderId) else mutable.Set.empty[Long]
    val tokens: mutable.Set[String] = mutable.Set.from(firstTokens)
    var lastSenderId: Long = first.senderId
    var lastAtMs: Long = first.timestampMs

    def add(m: LineMessage, mTokens: Set[String]): Unit = {
      msgs += m
      if (m.messageId > 0L) msgIds += m.messageId
      if (m.senderId > 0L) senderIds += m.senderId
      tokens ++= mTokens
      lastSenderId = m.senderId
      if (m.timestampMs > 0L) lastAtMs = m.timestampMs
    }
  }

  def group(
    historyChronological: Seq[LineMessage],
    botSelfId: Long,
    characterName: String,
    maxLines: Int = 4,
    windowMaxMsgs: Int = 12,
    windowMaxAgeMs: Long = 180_000L,
    nowMs: Long = System.currentTimeMillis(),
  ): List[CandidateLine] = {
    val lastBotIdx = historyChronological.lastIndexWhere(_.isBot)
    val afterBot =
      if (lastBotIdx >= 0) historyChronological.drop(lastBotIdx + 1)
      else historyChronological
    val recentTail = afterBot.filterNot(_.isBot).takeRight(math.max(1, windowMaxMsgs))
    val timeFiltered =
      if (windowMaxAgeMs <= 0L || nowMs <= 0L) recentTail
      else
        recentTail.filter { m =>
          m.timestampMs <= 0L || (nowMs - m.timestampMs) <= windowMaxAgeMs
        }
    val nonEmpty = timeFiltered.filter(m => Option(m.expandedText).exists(_.trim.nonEmpty))
    if (nonEmpty.isEmpty) Nil
    else {
      val substantive =
        if (nonEmpty.sizeIs <= 1) nonEmpty
        else {
          val filtered = nonEmpty.filterNot(isPureWaterFiller)
          if (filtered.nonEmpty) filtered else nonEmpty.takeRight(1)
        }

      val clusters = mutable.ArrayBuffer.empty[MutableCluster]
      substantive.foreach { m =>
        val tok = extractTokens(m.expandedText)
        val replyIds = ReplyExpand.extractIds(m.rawText)
        val atIds = ReplyExpand.extractAtQQIds(m.rawText)

        val matchedByReply =
          if (replyIds.isEmpty) None
          else clusters.reverseIterator.find(c => replyIds.exists(c.msgIds.contains))

        val matched = matchedByReply.orElse {
          clusters.lastOption.filter { last =>
            val gapOk =
              (m.timestampMs <= 0L || last.lastAtMs <= 0L) ||
                math.abs(m.timestampMs - last.lastAtMs) <= 30_000L
            val sameSender = m.senderId > 0L && m.senderId == last.lastSenderId && gapOk
            val closeGapOk =
              m.timestampMs > 0L && last.lastAtMs > 0L &&
                math.abs(m.timestampMs - last.lastAtMs) <= 25_000L
            val atInLast =
              closeGapOk && atIds.exists(id => id > 0L && id != botSelfId && last.senderIds.contains(id))
            val topicOverlap =
              closeGapOk && tok.nonEmpty && last.tokens.intersect(tok).nonEmpty
            sameSender || atInLast || topicOverlap
          }
        }

        matched match {
          case Some(c) => c.add(m, tok)
          case None    => clusters += new MutableCluster(m, tok)
        }
      }

      val newestMsg = substantive.last
      val cap = math.max(1, maxLines)
      val indexed = clusters.zipWithIndex.toList
      val selectedIndices: Set[Int] =
        if (indexed.sizeIs <= cap) indexed.map(_._2).toSet
        else {
          // 优先保留最新线和点名/引用机器人线，其余保留最近活跃线
          val priority = indexed.sortBy { case (c, idx) =>
            val botHit =
              if (c.msgs.exists(m => isBotDirected(m, botSelfId, characterName))) 1 else 0
            val isLast = if (idx == indexed.size - 1) 1 else 0
            (isLast, botHit, idx)
          }
          priority.takeRight(cap).map(_._2).toSet
        }

      val kept = indexed.collect { case (c, idx) if selectedIndices.contains(idx) => c }
      kept.zipWithIndex.map { case (c, idx) =>
        buildCandidate(
          id = s"L${idx + 1}",
          msgs = c.msgs.toList,
          isLatest = c.msgs.lastOption.exists(m => m eq newestMsg),
          botSelfId = botSelfId,
          characterName = characterName,
        )
      }
    }
  }

  private def buildCandidate(
    id: String,
    msgs: List[LineMessage],
    isLatest: Boolean,
    botSelfId: Long,
    characterName: String,
  ): CandidateLine = {
    val collapsedTurns = mutable.ArrayBuffer.empty[(Long, String, mutable.ArrayBuffer[String])]
    msgs.foreach { m =>
      val who = Option(m.senderName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${m.senderId}")
      val text = m.expandedText.replace('\n', ' ').replaceAll("\\s+", " ").trim
      if (text.nonEmpty) {
        collapsedTurns.lastOption match {
          case Some((sid, _, buf)) if sid == m.senderId && m.senderId > 0L =>
            buf += text
          case _ =>
            collapsedTurns += ((m.senderId, who, mutable.ArrayBuffer(text)))
        }
      }
    }
    val turns = collapsedTurns
      .takeRight(3)
      .map { case (_, who, parts) => s"$who：${clipText(parts.mkString(" / "), 90)}" }
      .toList
    val speakers = collapsedTurns.map(_._2).distinct.toList
    val last = msgs.last
    val botSignal = msgs.exists(m => isBotDirected(m, botSelfId, characterName))
    val question = msgs.exists(m => looksLikeQuestion(m.expandedText))
    val msgIds = msgs.iterator.map(_.messageId).filter(_ > 0L).toList
    val senderIds = msgs.iterator.map(_.senderId).filter(_ > 0L).toSet
    CandidateLine(
      id = id,
      lastMessageId = last.messageId,
      lastSenderId = last.senderId,
      speakers = speakers,
      turns = turns,
      isLatest = isLatest,
      mentionsOrQuotesBot = botSignal,
      hasQuestion = question,
      turnCount = msgs.size,
      lastAtMs = last.timestampMs,
      messageIds = msgIds,
      senderIds = senderIds,
    )
  }

  private def isBotDirected(m: LineMessage, botSelfId: Long, characterName: String): Boolean =
    m.quotedBot ||
      (botSelfId > 0L && ReplyExpand.containsAtBot(m.rawText, botSelfId)) ||
      ChatFallbackService.mentionsCharacterName(m.rawText, characterName)

  private def isPureWaterFiller(m: LineMessage): Boolean = {
    if (ReplyExpand.containsReply(m.rawText) || m.rawText.contains("[CQ:at")) false
    else {
      val t = Option(m.expandedText).getOrElse("").trim
      t.isEmpty || WaterWords.contains(t)
    }
  }

  private def looksLikeQuestion(text: String): Boolean = {
    val t = Option(text).getOrElse("")
    QuestionHints.exists(t.contains)
  }

  private def clipText(s: String, maxChars: Int): String =
    if (s.length <= maxChars) s else s.take(maxChars) + "…"

  private[llm] def extractTokens(text: String): Set[String] = {
    val cleaned = Option(text)
      .getOrElse("")
      .replaceAll("""\[CQ:[^\]]*\]""", " ")
      .replaceAll("""\[引用\][^：\n]*：""", " ")
      .replaceAll("""[^\p{IsHan}a-zA-Z0-9]+""", " ")
      .trim
    if (cleaned.isEmpty) Set.empty
    else {
      val out = Set.newBuilder[String]
      cleaned.split("""\s+""").foreach { seg =>
        val s = seg.trim.toLowerCase
        if (s.length >= 2 && !StopWords.contains(s)) {
          if (s.forall(c => c <= 127)) {
            out += s
          } else {
            var i = 0
            while (i + 2 <= s.length) {
              val g = s.substring(i, i + 2)
              if (!StopWords.contains(g)) out += g
              i += 1
            }
          }
        }
      }
      out.result()
    }
  }
}
