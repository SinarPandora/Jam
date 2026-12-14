package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{NameShutMute, ReplyGate, TopicCardReplyGate, TopicShiftSilence}
import o.lartifa.jam.llm.memory.MemoryEngine
import o.lartifa.jam.llm.memory.social.SocialNameGuard
import o.lartifa.jam.llm.memory.topic_card.{NearIdleCut, TopicCardMemoryEngine}
import java.time.LocalDateTime
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.pool.{
  ExpressionJargonPool,
  JamContext,
  MessagePool,
  PersonaFactsPool,
  SemanticEmojiPool,
  SocialMemoryPool,
}
import zio.{Duration, Task, ZIO}

/**
 * 引用展开、近闲窗口与历史裁剪。
 */
private[llm] trait ChatFallbackExpand { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

  /** 把 [CQ:reply]/[CQ:at] 换成正文/人名；查不到则原样或 @QQ号。 */
  protected def expandReplies(event: ChatMessage, text: String): Task[String] =
    expandRepliesWithQuotes(event, text).map(_._1)

  protected def expandRepliesWithQuotes(
    event: ChatMessage,
    text: String,
  ): Task[(String, List[MessageRecord])] = {
    val chat = ChatInfo(event)
    val src = Option(text).getOrElse("")
    if (src.isEmpty) ZIO.succeed((src, Nil))
    else {
      val replyIds = ReplyExpand.extractIds(src)
      val atIds = ReplyExpand.extractAtQQIds(src)
      if (replyIds.isEmpty && atIds.isEmpty) ZIO.succeed((src, Nil))
      else {
        val charName = characterName()
        for {
          replyPairs <- ZIO.foreach(replyIds)(id => lookupMessageById(id).map(id -> _))
          foundById = replyPairs.toMap
          quotedRecords = replyPairs.iterator.flatMap(_._2).toList
          fromReplies =
            replyPairs.iterator.collect {
              case (_, Some(record)) =>
                val who = SocialNameGuard.sanitizeDisplayName(record.senderName, record.senderId).getOrElse("")
                if (who.nonEmpty) Some(record.senderId -> who) else None
            }.flatten.toMap
          // 引用发言人 + @ 目标都查一遍：有首选称呼时盖过群名片
          nameIds =
            (atIds ++ fromReplies.keysIterator.toList).filter(id => id > 0 && id != event.selfId).distinct
          lookedUp <- ZIO.foreach(nameIds)(id => lookupSenderName(chat, id).map(id -> _))
        } yield {
          val fromLookup = lookedUp.iterator.collect { case (id, Some(name)) => id -> name }.toMap
          val nameOf: Long => Option[String] = { id =>
            if (id == event.selfId && charName.nonEmpty) Some(charName)
            else fromLookup.get(id).orElse(fromReplies.get(id))
          }
          val expanded = ReplyExpand.expandForChat(
            src,
            id =>
              foundById.get(id).flatten.map { record =>
                val who =
                  if (event.selfId > 0L && record.senderId == event.selfId) "你"
                  else
                    nameOf(record.senderId)
                      .orElse(SocialNameGuard.sanitizeDisplayName(record.senderName, record.senderId))
                      .getOrElse(s"用户${record.senderId}")
                ReplyExpand.formatQuote(who, Option(record.message).getOrElse(""))
              },
            nameOf,
          )
          (expanded, quotedRecords)
        }
      }
    }
  }

  /** 近窗闲置硬切：过期原文不进 prompt（本轮除外，本轮不在 history 里）。 */
  protected def nearIdleDialogueWindow(
    collapsedNewestFirst: Seq[MessageRecord],
    selfId: Long,
    c: LLMChatConfig,
  ): Seq[MessageRecord] = {
    val hours = c.topicCard.nearIdleHours
    val kept = NearIdleCut.keepMessages(collapsedNewestFirst, selfId, LocalDateTime.now(), hours)
    if (hours > 0 && kept.size < collapsedNewestFirst.size)
      JamContext.runZIO(
        ZIO.logDebug(
          s"对话近窗闲置硬切：${collapsedNewestFirst.size}→${kept.size}（near_idle_hours=$hours）",
        ),
      )
    kept
  }

  protected def expandHistoryRecords(
    histRaw: Seq[MessageRecord],
    fullPool: Seq[MessageRecord],
    nameOf: Long => Option[String],
    selfId: Long,
  ): Task[Seq[MessageRecord]] = {
    val inMem = fullPool.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
    val missingIds =
      histRaw.iterator
        .flatMap(r => ReplyExpand.extractIds(Option(r.message).getOrElse("")))
        .filterNot(inMem.contains)
        .distinct
        .take(10)
        .toList
    ZIO
      .foreach(missingIds)(id => lookupMessageById(id).orLogDefault("引用消息补全失败", None).map(id -> _))
      .map { fetched =>
        val lookup = inMem ++ fetched.iterator.collect { case (id, Some(rec)) => id -> rec }.toMap
        histRaw.map { r =>
          val msg = Option(r.message).getOrElse("")
          val withQuotes =
            if (!ReplyExpand.containsReply(msg)) msg
            else
              ReplyExpand.expand(
                msg,
                id =>
                  lookup.get(id).map { q =>
                    val who =
                      if (selfId > 0L && q.senderId == selfId) "你"
                      else
                        nameOf(q.senderId)
                          .orElse(SocialNameGuard.sanitizeDisplayName(q.senderName, q.senderId))
                          .getOrElse(s"用户${q.senderId}")
                    ReplyExpand.formatQuote(who, ReplyExpand.expandMentions(Option(q.message).getOrElse(""), nameOf))
                  },
              )
          r.copy(message = ReplyExpand.expandMentions(withQuotes, nameOf))
        }
      }
  }

  protected def expandCandidateTriggerLine(
    triggerEvent: ChatMessage,
    histById: Map[Long, MessageRecord],
    nameOf: Long => Option[String],
    preferred: Map[Long, String],
  ): Task[TopicLineGrouper.LineMessage] = {
    val raw = Option(triggerEvent.message).getOrElse("")
    val replyIds = ReplyExpand.extractIds(raw)
    val missingIds = replyIds.filterNot(histById.contains)
    ZIO
      .foreach(missingIds)(id => lookupMessageById(id).orLogDefault("触发句引用补全失败", None).map(id -> _))
      .map { fetched =>
        val lookup = histById ++ fetched.iterator.collect { case (id, Some(rec)) => id -> rec }.toMap
        val quotesBot =
          triggerEvent.selfId > 0L &&
            replyIds.exists(id => lookup.get(id).exists(_.senderId == triggerEvent.selfId))
        val expanded = ReplyExpand.expandForChat(
          raw,
          id =>
            lookup.get(id).map { q =>
              val who =
                if (triggerEvent.selfId > 0L && q.senderId == triggerEvent.selfId) "你"
                else
                  nameOf(q.senderId)
                    .orElse(SocialNameGuard.sanitizeDisplayName(q.senderName, q.senderId))
                    .getOrElse(s"用户${q.senderId}")
              ReplyExpand.formatQuote(who, ReplyExpand.expandMentions(Option(q.message).getOrElse(""), nameOf))
            },
          nameOf,
        )
        TopicLineGrouper.LineMessage(
          messageId = triggerEvent.messageId,
          senderId = triggerEvent.senderId,
          senderName = ChatPromptBuilder.speakerOf(
            triggerEvent,
            triggerEvent.selfId,
            preferred.getOrElse(triggerEvent.senderId, ""),
          ),
          rawText = raw,
          expandedText = expanded,
          timestampMs = System.currentTimeMillis(),
          isBot = false,
          quotedBot = quotesBot,
        )
      }
  }

  protected def saveBotReply(event: ChatMessage, text: String, messageId: Long): Task[Boolean] =
    recordBotReplyWithId match {
      case Some(fn) => fn(event, text, messageId)
      case None =>
        if ((recordBotReply eq ChatFallbackService.DefaultRecordBotReply) && messageId > 0L)
          JamContext.messagePool.recordBotSaid(event, text, messageId)
        else
          recordBotReply(event, text)
    }
}
