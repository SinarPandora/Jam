package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.gate.{TopicShiftSilence, TopicShiftSilenceLogic}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient, OpenAiEmbeddingClient, PgVectorLiteral}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.ChatTopicCardPool
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.ConcurrentHashMap

/**
 * 话题卡 reflect / apply 写路径：从 [[TopicCardMemoryEngine]] 外移压行数。
 */
private[topic_card] trait TopicCardEngineWrite {
  protected def pool: ChatTopicCardPool
  protected def embedder: OpenAiEmbeddingClient
  protected def chatClient: OpenAiChatClient
  protected def cfg: () => LLMChatConfig
  protected def topicShiftSilence: TopicShiftSilence
  protected def latestTopicByChat: ConcurrentHashMap[String, ActiveTopicSnapshot]

  protected def reflectActions(
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    t: Long,
  ): Task[List[TopicCardAction]] = {
    val c = cfg()
    if (c.resolvedReflectApiKey.isBlank) {
      ZIO.succeed(TopicCardReflector.fallbackAction(batch, open, t).toList)
    } else {
      val prompt = TopicCardReflector.buildPrompt(batch, open)
      chatClient
        .complete(prompt.system, prompt.user, reflect = true)
        .map { raw =>
          TopicCardReflector.parseActionsStrict(raw, open.map(_.id).toSet) match {
            case Some(actions) => actions
            case None          => TopicCardReflector.fallbackAction(batch, open, t).toList
          }
        }
        .catchAll { err =>
          ZIO
            .logDebug(s"topic_card reflect 失败，降级：${err.getMessage}")
            .as(TopicCardReflector.fallbackAction(batch, open, t).toList)
        }
    }
  }

  protected def applyAction(
    chat: ChatInfo,
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    action: TopicCardAction,
    t: Long,
    armTopicSilence: Boolean,
  ): Task[Unit] = {
    val now = LocalDateTime.ofInstant(Instant.ofEpochMilli(t), ZoneId.systemDefault())
    val firstMsg = batch.map(_.messageId).filter(_ > 0).minOption.getOrElse(0L)
    val lastMsg = batch.map(_.messageId).filter(_ > 0).maxOption.getOrElse(0L)
    action match {
      case TopicCardAction.CreateCard(title, summary, participants, messageCount) =>
        val botInvolved = batch.exists(_.isBot)
        for {
          embPair <- embedTextWithVector(s"$title\n$summary")
          (embLit, embVec) = embPair
          _ <- pool
            .insertCard(
              chat = chat,
              title = title,
              summary = summary,
              participants = participants.mkString("、"),
              messageCount = messageCount,
              firstMsgId = firstMsg,
              lastMsgId = lastMsg,
              embeddingLiteral = embLit,
              startedAt = now,
              lastActiveAt = now,
            )
            .unit
          _ <- ZIO.succeed {
            latestTopicByChat.put(
              chat.serialize,
              ActiveTopicSnapshot(
                title = title,
                participants = participants.mkString("、"),
                messageCount = messageCount,
                lastActiveAtMs = t,
                embedding = embVec,
                botParticipated = botInvolved,
              ),
            )
          }
          _ <- {
            val hadRecentActiveCard = open.exists { c =>
              t - c.lastActiveAt.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli <= 120_000L
            }
            val gate = cfg().replyGate
            if (
              armTopicSilence &&
              !botInvolved &&
              messageCount >= 2 &&
              !hadRecentActiveCard &&
              chat.chatType == MessageType.GROUP &&
              TopicShiftSilenceLogic.isEnabled(gate)
            ) {
              val shownTopic = Option(title).map(_.trim).filter(_.nonEmpty).getOrElse("新话题")
              topicShiftSilence.arm(chat.serialize, title, t) *>
                ZIO.logInfo(
                  s"换题静默已开启：群=${chat.serialize}，话题=$shownTopic，上限=${gate.topicShiftQuietMessages}条/${gate.topicShiftQuietMs / 1000L}s",
                )
            } else ZIO.unit
          }
        } yield ()
      case TopicCardAction.UpdateCard(id, title, summary, participants, messageCountDelta) =>
        val old = open.find(_.id == id)
        val mergedPeople =
          (old.map(o => splitPeople(o.participants)).getOrElse(Nil) ++ participants).distinct
        val mc = old.map(_.messageCount).getOrElse(0) + math.max(1, messageCountDelta)
        val prevBot = Option(latestTopicByChat.get(chat.serialize)).exists(_.botParticipated)
        for {
          embPair <- embedTextWithVector(s"$title\n$summary")
          (embLit, embVec) = embPair
          _ <- pool
            .updateCard(
              chat = chat,
              id = id,
              title = title,
              summary = summary,
              participants = mergedPeople.mkString("、"),
              messageCount = mc,
              lastMsgId = if (lastMsg > 0) lastMsg else old.map(_.lastMsgId).getOrElse(0L),
              embeddingLiteral = embLit,
              lastActiveAt = now,
            )
            .unit
          _ <- ZIO.succeed {
            latestTopicByChat.put(
              chat.serialize,
              ActiveTopicSnapshot(
                title = title,
                participants = mergedPeople.mkString("、"),
                messageCount = mc,
                lastActiveAtMs = t,
                embedding = embVec,
                botParticipated = prevBot || batch.exists(_.isBot),
              ),
            )
          }
        } yield ()
    }
  }

  protected def embedText(text: String): Task[Option[String]] =
    embedTextWithVector(text).map(_._1)

  protected def embedTextWithVector(text: String): Task[(Option[String], Option[Array[Float]])] = {
    val c = cfg()
    if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank)
      ZIO.succeed((None, None))
    else
      embedder
        .embed(text.take(800))
        .map { arr =>
          if (arr.isEmpty) (None, None)
          else (Some(PgVectorLiteral.fromFloats(arr)), Some(arr))
        }
        .catchAll { err =>
          ZIO.logDebug(s"topic_card 嵌入失败：${err.getMessage}").as((None, None))
        }
  }

  protected def splitPeople(raw: String): List[String] =
    Option(raw).getOrElse("").split("[,，、]").iterator.map(_.trim).filter(_.nonEmpty).toList
}
