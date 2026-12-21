package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{NameShutMute, ReplyGate, TopicCardReplyGate, TopicShiftSilence}
import o.lartifa.jam.llm.memory.MemoryEngine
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
 * 气泡发送、看图归因收口、人设/表达/表情加载。
 */
private[llm] trait ChatFallbackDelivery { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

  protected def deliverMultiLineBubbles(
    event: ChatMessage,
    chat: ChatInfo,
    bubbles: List[ChatFallbackService.OutboundBubble],
    emoji: Option[String],
    placeholder: String,
    justSaid: String,
    engine: MemoryEngine,
    c: LLMChatConfig,
    replyToken: Option[ReplyToken],
    deepThink: Boolean,
    isCatchUp: Boolean = false,
  ): Task[Unit] = {
    val primarySender = bubbles.lastOption.map(_.targetSenderId).filter(_ > 0L).getOrElse(event.senderId)
    def loop(
      remaining: List[ChatFallbackService.OutboundBubble],
      index: Int,
      sent: List[String],
    ): Task[Unit] =
      remaining match {
        case Nil =>
          val joined = sent.mkString("\n")
          val doneLog =
            if (isCatchUp)
              ZIO.logInfo(s"离开补看结果（实际发出=${sent.size}条）：群=${chat.serialize}")
            else ZIO.unit
          if (sent.isEmpty) doneLog
          else
            doneLog *>
              ZIO.succeed(TopicStallTracker.shared.noteBotReply(chat.serialize, joined)) *>
              (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize)) else ZIO.unit) *>
              replyGate().recordSpoke(chat, System.currentTimeMillis(), primarySender) *>
              topicShiftSilence.breakSilence(chat.serialize) *>
              engine
                .observeAfterReply(event, justSaid, joined)
                .catchAll { err =>
                  ZIO.logDebug(s"会话记忆观察失败：${err.getMessage}")
                }
        case head :: tail =>
          if (!coordinator.stillCurrent(chat.serialize, replyToken))
            if (isCatchUp)
              ZIO.logInfo(s"离开补看中断（已有更新回复，已发出=${sent.size}条）：群=${chat.serialize}")
            else ZIO.logDebug("已有更新的回复，丢掉这句")
          else {
            val outbound =
              if (tail.isEmpty) emoji.map(e => s"${head.outboundText}\n$e").getOrElse(head.outboundText)
              else head.outboundText
            val sendOne =
              ZIO
                .attempt(event.respond(outbound))
                .flatMap { sentId =>
                  saveBotReply(event, head.plainText, sentId)
                    .catchAll { err =>
                      ZIO.logDebug(s"记下自己说的话失败：${err.getMessage}").as(false)
                    }
                    .unit
                } *>
                (if (index == 0)
                   recordReplyPlaceholder(event, placeholder)
                     .catchAll(err => ZIO.logDebug(s"写入回复占位失败：${err.getMessage}").as(false))
                     .unit
                 else ZIO.unit)
            val waitNext =
              if (tail.isEmpty) ZIO.unit
              else {
                val waitMs = TypingDelay.millis(tail.head.plainText, c.typingCharsPerSec, c.typingMaxMs)
                ZIO.sleep(Duration.fromMillis(waitMs))
              }
            sendOne *> waitNext *> loop(tail, index + 1, sent :+ head.plainText)
          }
      }
    loop(bubbles, 0, Nil)
  }

  protected def completeWithAttributionGuard(
    system: String,
    user: String,
    tokenBudget: Int,
    webSearch: Boolean,
    images: List[OpenAiChatClient.LabeledImage],
    imageDetail: String,
    deepThink: Boolean,
    photoSenders: Set[String],
    nonPhotoSpeakers: Set[String],
  ): Task[String] =
    client
      .completeAttributed(
        system = system,
        user = user,
        maxTokensOverride = Some(tokenBudget),
        webSearch = webSearch,
        images = images,
        imageDetail = imageDetail,
        deepThink = deepThink,
      )
      .flatMap { firstReply =>
        ImageAttributionGuard.findMisattributedSpeaker(firstReply, photoSenders, nonPhotoSpeakers) match {
          case None => ZIO.succeed(firstReply)
          case Some(badWho) =>
            val trueSenders = photoSenders.toList.sorted.mkString("、")
            val correction =
              s"\n\n[纠偏] 你上一句错把「$badWho」说成发图人了。实际上发图的只有：$trueSenders，「$badWho」没有发图。请重新回复，只顺着「$badWho」刚说的话或只评图，不要再把图安到「$badWho」头上。"
            ZIO.logWarning(
              s"拦截到图片归属疑似认错：「$badWho」未发图却被说成发图；真发图人=$trueSenders；触发纠偏重写；原句=${firstReply.take(120)}",
            ) *>
              client
                .completeAttributed(
                  system = system,
                  user = user + correction,
                  maxTokensOverride = Some(tokenBudget),
                  webSearch = webSearch,
                  images = images,
                  imageDetail = imageDetail,
                  deepThink = deepThink,
                )
                .flatMap { retried =>
                  ImageAttributionGuard.findMisattributedSpeaker(retried, photoSenders, nonPhotoSpeakers) match {
                    case None => ZIO.succeed(retried)
                    case Some(stillBad) =>
                      ZIO.logWarning(s"纠偏重写后仍错指「$stillBad」发图，丢弃本条回复").as("")
                  }
                }
                .catchAll { err =>
                  ZIO.logWarning(s"纠偏重写失败（${err.getMessage}），丢弃原疑似认错回复").as("")
                }
        }
      }

  protected def deliverBubbles(
    event: ChatMessage,
    chat: ChatInfo,
    parts: List[String],
    emoji: Option[String],
    placeholder: String,
    justSaid: String,
    engine: MemoryEngine,
    c: LLMChatConfig,
    replyToken: Option[ReplyToken],
    markLull: Boolean,
    deepThink: Boolean,
  ): Task[Unit] = {
    def loop(remaining: List[String], index: Int, sent: List[String]): Task[Unit] =
      remaining match {
        case Nil =>
          val joined = sent.mkString("\n")
          if (sent.isEmpty) ZIO.unit
          else
            ZIO.succeed(TopicStallTracker.shared.noteBotReply(chat.serialize, joined)) *>
              (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize)) else ZIO.unit) *>
              replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
              topicShiftSilence.breakSilence(chat.serialize) *>
              (if (markLull) replyGate().markLullSpoken(chat) else ZIO.unit) *>
              engine
                .observeAfterReply(event, justSaid, joined)
                .catchAll { err =>
                  ZIO.logDebug(s"会话记忆观察失败：${err.getMessage}")
                }
        case head :: tail =>
          if (!coordinator.stillCurrent(chat.serialize, replyToken))
            ZIO.logDebug("已有更新的回复，丢掉这句")
          else {
            val outbound =
              if (tail.isEmpty) emoji.map(e => s"$head\n$e").getOrElse(head)
              else head
            val sendOne =
              ZIO
                .attempt(event.respond(outbound))
                .flatMap { sentId =>
                  saveBotReply(event, head, sentId)
                    .catchAll { err =>
                      ZIO.logDebug(s"记下自己说的话失败：${err.getMessage}").as(false)
                    }
                    .unit
                } *>
                (if (index == 0)
                   recordReplyPlaceholder(event, placeholder)
                     .catchAll(err => ZIO.logDebug(s"写入回复占位失败：${err.getMessage}").as(false))
                     .unit
                 else ZIO.unit)
            val waitNext =
              if (tail.isEmpty) ZIO.unit
              else {
                val waitMs = TypingDelay.millis(tail.head, c.typingCharsPerSec, c.typingMaxMs)
                ZIO.sleep(Duration.fromMillis(waitMs))
              }
            sendOne *> waitNext *> loop(tail, index + 1, sent :+ head)
          }
      }
    loop(parts, 0, Nil)
  }

  private[llm] def loadPersonaFacts(
    queryText: String,
    c: LLMChatConfig,
    recentPlain: Seq[String] = Nil,
  ): Task[String] = {
    val inlineBody = ChatFallbackService.formatInlinePersonaFacts(c.personaFactsText)
    if (
      c.personaFactsInlineMaxChars > 0 &&
      inlineBody.nonEmpty &&
      inlineBody.length <= c.personaFactsInlineMaxChars
    ) ZIO.succeed(inlineBody)
    else if (c.personaFactsTopK <= 0 || c.embeddingModel.isBlank) ZIO.succeed("")
    else {
      val query =
        (recentPlain.takeRight(2).map(_.trim).filter(_.nonEmpty) :+ Option(queryText).getOrElse(""))
          .map(_.trim)
          .filter(_.nonEmpty)
          .mkString("\n")
      if (query.isBlank) ZIO.succeed("")
      else
        embedder
          .embed(query)
          .flatMap { vec =>
            val lit = PgVectorLiteral.fromFloats(vec)
            val maxDist = 1.0 - c.personaFactsMinScore
            PersonaFactsPool.shared.recallByVector(lit, c.personaFactsTopK, maxDist).map { hits =>
              if (hits.isEmpty) ""
              else hits.map(f => s"- $f").mkString("\n")
            }
          }
          .catchAll { err =>
            ZIO.logDebug(s"详细设定召回失败：${err.getMessage}").as("")
          }
    }
  }

  protected def loadExpressionHabits(chat: ChatInfo, queryText: String, c: LLMChatConfig): Task[String] =
    if (!c.useExpression) ZIO.succeed("")
    else if (c.useVectorExpression && c.embeddingModel.nonEmpty && queryText.nonEmpty) {
      embedder
        .embed(queryText)
        .flatMap { vec =>
          val lit = PgVectorLiteral.fromFloats(vec)
          val maxDist = 1.0 - c.vectorMinScore
          ExpressionJargonPool.shared
            .sampleExpressionHabitsByVector(chat, lit, c.expressionSampleSize, maxDist)
            .flatMap { hit =>
              if (hit.nonEmpty) ZIO.succeed(hit)
              else ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)
            }
        }
        .catchAll { err =>
          ZIO.logDebug(s"表达向量召回失败，回落采样：${err.getMessage}") *>
            ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)
        }
    } else ExpressionJargonPool.shared.sampleExpressionHabits(chat, c.expressionSampleSize)

  protected def pickEmoji(cleaned: String, c: LLMChatConfig): Task[Option[String]] =
    if (cleaned.isEmpty || !c.appendEmoji) ZIO.succeed(None)
    else if (c.useVectorEmoji && c.embeddingModel.nonEmpty) {
      embedder
        .embed(cleaned)
        .flatMap { vec =>
          val lit = PgVectorLiteral.fromFloats(vec)
          val maxDist = 1.0 - c.vectorMinScore
          SemanticEmojiPool.shared.pickByVector(lit, maxDist).flatMap {
            case some @ Some(_) => ZIO.succeed(some)
            case None => SemanticEmojiPool.shared.pickForText(cleaned)
          }
        }
        .catchAll { err =>
          ZIO.logDebug(s"表情向量召回失败，回落关键词：${err.getMessage}") *>
            SemanticEmojiPool.shared.pickForText(cleaned)
        }
    } else SemanticEmojiPool.shared.pickForText(cleaned)
}
