package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.LLMChatConfig
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.preference.PreferenceStance.{Curious, Love}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, MessagePool}
import o.lartifa.jam.common.util.LoggedFallback.*
import zio.{Task, ZIO}

import java.time.{LocalDateTime, ZonedDateTime}

/**
 * 就寝推梦选题编排：从开闲聊的群拉当日活跃话题卡，用喜好过滤/排序，最多返回若干条。
 * 不写梦、不私聊主人。
 */
class DreamTopicPickService(
  topicPool: ChatTopicCardPool = ChatTopicCardPool.shared,
  messages: MessagePool = new MessagePool(),
  preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
) {
  private def debug(msg: String): Unit =
    try Option(JamContext.loggerFactory.get()).foreach(_.getLogger(classOf[DreamTopicPickService]).debug(msg))
    catch { case _: Throwable => () }

  /**
   * @param chats   开着闲聊的会话（私聊会被丢掉）
   * @param sleepAt 就寝时刻；空则用配置时区的现在
   */
  def pickDreamTopics(
    chats: Seq[ChatInfo],
    sleepAt: Option[ZonedDateTime] = None,
  ): Task[List[DreamTopicPicker.ScoredTopic]] = {
    val c = cfg()
    val zone = DreamDayBoundary.zoneOf(c.dreamDayBoundaryZone)
    val sleep = sleepAt.getOrElse(ZonedDateTime.now(zone))
    val dayStart = DreamDayBoundary.dayStart(sleep, c.dreamDayBoundaryHour).toLocalDateTime
    val sleepLocal = sleep.withZoneSameInstant(zone).toLocalDateTime
    val maxTopics = math.max(0, c.dreamMaxTopics)
    val groups = chats.filter(_.chatType == MessageType.GROUP)
    if (groups.isEmpty || maxTopics == 0 || !c.topicCard.preference.enabled) {
      ZIO.succeed(Nil)
    } else {
      ZIO
        .foreach(groups)(scoreGroup(_, dayStart, sleepLocal))
        .map { perGroup =>
          val picked = DreamTopicPicker.select(perGroup.flatten, maxTopics)
          if (picked.isEmpty)
            debug(s"推梦选题：日界 $dayStart～$sleepLocal 无喜欢/好奇话题")
          else
            debug(
              s"推梦选题：日界 $dayStart～$sleepLocal 选中 ${picked.size} 条（候选群 ${groups.size}）",
            )
          picked
        }
    }
  }

  def pickDreamLines(
    chats: Seq[ChatInfo],
    sleepAt: Option[ZonedDateTime] = None,
  ): Task[List[String]] =
    pickDreamTopics(chats, sleepAt).map(_.map(_.toDreamLine))

  private def scoreGroup(
    chat: ChatInfo,
    dayStart: LocalDateTime,
    sleepAt: LocalDateTime,
  ): Task[List[DreamTopicPicker.ScoredTopic]] = {
    val limit = 40
    topicPool
      .listRecentForMerge(chat, since = dayStart, limit = limit)
      .flatMap { cards =>
        val active = cards.filter { card =>
          !card.lastActiveAt.isBefore(dayStart) && !card.lastActiveAt.isAfter(sleepAt)
        }
        ZIO.foreach(active.toList)(scoreCard(chat, _, dayStart, sleepAt)).map(_.flatten)
      }
      .catchAll { err =>
        ZIO.succeed(debug(s"推梦选题读卡失败 ${chat.serialize}：${err.getMessage}")).as(Nil)
      }
  }

  private def scoreCard(
    chat: ChatInfo,
    card: ChatTopicCardRecord,
    dayStart: LocalDateTime,
    sleepAt: LocalDateTime,
  ): Task[Option[DreamTopicPicker.ScoredTopic]] = {
    val text = List(card.title, card.summary).map(_.trim).filter(_.nonEmpty).mkString(" ")
    if (text.isEmpty) ZIO.succeed(None)
    else {
      val matches = preference.matchForText(text, topicEmbedding = None, limit = 1)
      val hit = matches.headOption.filter(m => m.stance == Love || m.stance == Curious)
      hit match {
        case None => ZIO.succeed(None)
        case Some(m) =>
          dayHeat(chat, card, dayStart, sleepAt).map { heat =>
            Some(
              DreamTopicPicker.ScoredTopic(
                chat = chat,
                cardId = card.id,
                title = card.title,
                summary = card.summary,
                stance = m.stance,
                preferenceScore = m.score,
                byKeyword = m.byKeyword,
                dayHeat = heat,
              ),
            )
          }
      }
    }
  }

  /**
   * 本日热度：日界内、落在该卡 message_id 窗里的新消息条数。
   * 若卡的 started_at / last_active_at 都在日界内，可退化为卡上累计条数（新卡当日全部都算本日）。
   */
  private def dayHeat(
    chat: ChatInfo,
    card: ChatTopicCardRecord,
    dayStart: LocalDateTime,
    sleepAt: LocalDateTime,
  ): Task[Int] = {
    val whollyToday =
      !card.startedAt.isBefore(dayStart) && !card.lastActiveAt.isAfter(sleepAt)
    if (whollyToday) ZIO.succeed(math.max(0, card.messageCount))
    else
      messages
        .countGroupInWindow(
          groupId = chat.chatId,
          since = dayStart,
          until = sleepAt,
          minMessageId = math.min(card.firstMsgId, card.lastMsgId),
          maxMessageId = math.max(card.firstMsgId, card.lastMsgId),
        )
        .orLogDefault("话题卡本日热度统计失败", 0)
  }
}

object DreamTopicPickService {
  val shared: DreamTopicPickService = new DreamTopicPickService()
}
