package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.{BotPreferenceRecord, ChatTopicCardRecord, MessageRecord}
import o.lartifa.jam.llm.LLMChatConfig
import o.lartifa.jam.llm.memory.preference.{
  PreferenceMatch,
  PreferenceMemoryService,
  PreferenceSettings,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, MessagePool}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}

class DreamTopicPickServiceSpec extends AnyFlatSpec with Matchers {

  private def stubCfg(prefOn: Boolean = true): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk",
      model = "m",
      persona = "p",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      debounceMs = 0,
      replyFrequency = 100,
      immediateOnAt = true,
      immediateOnPrivate = true,
      useExpression = false,
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = true,
      dreamContextSize = 12,
      topicCard = TopicCardSettings(preference = PreferenceSettings(enabled = prefOn)),
    )



  "DreamTopicPickService" should "ignore private chats and return empty without hitting groups" in {
    val svc = new DreamTopicPickService(cfg = () => stubCfg())
    val lines = TestSupport.runZio(
      svc.pickDreamLines(Seq(ChatInfo(MessageType.PRIVATE, 42L))),
    )
    lines shouldBe Nil
  }

  it should "return empty when preference is disabled" in {
    val svc = new DreamTopicPickService(cfg = () => stubCfg(prefOn = false))
    val lines = TestSupport.runZio(
      svc.pickDreamLines(Seq(ChatInfo(MessageType.GROUP, 1L))),
    )
    lines shouldBe Nil
  }

  it should "rank by today heat not lifetime message_count for cross-day cards" in {
    val zone = ZoneId.of("Asia/Shanghai")
    val sleep = ZonedDateTime.of(2026, 12, 8, 3, 0, 0, 0, zone)
    val dayStart = LocalDateTime.of(2026, 12, 8, 2, 0)
    val chat = ChatInfo(MessageType.GROUP, 100L)
    // 老卡：累计 999，但日界内只新说 1 条；新卡：整卡都在本日，message_count=10
    val oldCard = ChatTopicCardRecord(
      id = 1L,
      chatType = MessageType.GROUP,
      chatId = 100L,
      title = "老话题",
      summary = "续聊",
      messageCount = 999,
      firstMsgId = 10L,
      lastMsgId = 20L,
      startedAt = dayStart.minusDays(3),
      lastActiveAt = dayStart.plusHours(1),
      updatedAt = dayStart.plusHours(1),
    )
    val newCard = ChatTopicCardRecord(
      id = 2L,
      chatType = MessageType.GROUP,
      chatId = 100L,
      title = "新话题",
      summary = "今天热聊",
      messageCount = 10,
      firstMsgId = 100L,
      lastMsgId = 110L,
      startedAt = dayStart.plusMinutes(30),
      lastActiveAt = dayStart.plusMinutes(50),
      updatedAt = dayStart.plusMinutes(50),
    )
    val loveRec = BotPreferenceRecord(
      id = 1L,
      topic = "x",
      valence = 80,
      engagement = 50,
      lastTriggeredAt = dayStart,
      updatedAt = dayStart,
    )
    val topicPool = new ChatTopicCardPool(null) {
      override def listRecentForMerge(
        c: ChatInfo,
        since: LocalDateTime,
        limit: Int,
      ): Task[Seq[ChatTopicCardRecord]] =
        ZIO.succeed(Seq(oldCard, newCard))
    }
    val messages = new MessagePool(null) {
      override def countGroupInWindow(
        groupId: Long,
        since: LocalDateTime,
        until: LocalDateTime,
        minMessageId: Long,
        maxMessageId: Long,
      ): Task[Int] =
        if (minMessageId <= 20L && maxMessageId >= 10L) ZIO.succeed(1)
        else ZIO.succeed(0)
      override def listGroupInWindow(
        groupId: Long,
        since: LocalDateTime,
        until: LocalDateTime,
      ): Task[Seq[MessageRecord]] = ZIO.succeed(Nil)
    }
    val preference = new PreferenceMemoryService(cfg = () => stubCfg()) {
      override def matchForText(
        text: String,
        topicEmbedding: Option[Array[Float]],
        limit: Int,
      ): List[PreferenceMatch] =
        List(PreferenceMatch(loveRec, 0.9, byKeyword = true))
    }
    val svc = new DreamTopicPickService(
      topicPool = topicPool,
      messages = messages,
      preference = preference,
      cfg = () => stubCfg(),
    )
    val picked = TestSupport.runZio(svc.pickDreamTopics(Seq(chat), Some(sleep)))
    picked.map(_.cardId) shouldBe List(2L, 1L)
    picked.map(_.dayHeat) shouldBe List(10, 1)
  }

  it should "pick a love topic even when it ranks after the old 40-card cap" in {
    val zone = ZoneId.of("Asia/Shanghai")
    val sleep = ZonedDateTime.of(2026, 12, 15, 3, 0, 0, 0, zone)
    val dayStart = LocalDateTime.of(2026, 12, 14, 2, 0)
    val chat = ChatInfo(MessageType.GROUP, 713201079L)
    def card(id: Long, title: String, summary: String, minutes: Int): ChatTopicCardRecord =
      ChatTopicCardRecord(
        id = id,
        chatType = MessageType.GROUP,
        chatId = chat.chatId,
        title = title,
        summary = summary,
        messageCount = 2,
        firstMsgId = id * 10,
        lastMsgId = id * 10 + 1,
        startedAt = dayStart.plusHours(8).plusMinutes(minutes.toLong),
        lastActiveAt = dayStart.plusHours(8).plusMinutes(minutes.toLong),
        updatedAt = dayStart.plusHours(8).plusMinutes(minutes.toLong),
      )
    val noise = (1 to 44).map(i => card(i.toLong, s"闲聊${i}", "今晚刷屏", minutes = 100 - i))
    val loved = card(94L, "睡前看书", "有人提到看书", minutes = 10)
    val all = loved +: noise
    val loveRec = BotPreferenceRecord(
      id = 1L,
      topic = "看书",
      valence = 80,
      engagement = 50,
      lastTriggeredAt = dayStart,
      updatedAt = dayStart,
    )
    var seenLimit = 0
    val topicPool = new ChatTopicCardPool(null) {
      override def listRecentForMerge(
        c: ChatInfo,
        since: LocalDateTime,
        limit: Int,
      ): Task[Seq[ChatTopicCardRecord]] = {
        seenLimit = limit
        ZIO.succeed(all.sortBy(c => -c.lastActiveAt.atZone(zone).toInstant.toEpochMilli).take(limit))
      }
    }
    val preference = new PreferenceMemoryService(cfg = () => stubCfg()) {
      override def matchForText(
        text: String,
        topicEmbedding: Option[Array[Float]],
        limit: Int,
      ): List[PreferenceMatch] =
        if (text.contains("看书")) List(PreferenceMatch(loveRec, 1.0, byKeyword = true))
        else Nil
      override def loveKeywords(): List[String] = List("看书")
    }
    val messages = new MessagePool(null) {
      override def listGroupInWindow(
        groupId: Long,
        since: LocalDateTime,
        until: LocalDateTime,
      ): Task[Seq[MessageRecord]] = ZIO.succeed(Nil)
    }
    val svc = new DreamTopicPickService(
      topicPool = topicPool,
      messages = messages,
      preference = preference,
      cfg = () => stubCfg(),
    )
    val ranked = all.sortBy(c => -c.lastActiveAt.atZone(zone).toInstant.toEpochMilli)
    ranked.indexWhere(_.id == 94L) should be >= 40
    val picked = TestSupport.runZio(svc.pickDreamTopics(Seq(chat), Some(sleep)))
    seenLimit should be >= 45
    picked.map(_.cardId) shouldBe List(94L)
  }

  it should "pick a card whose chat mentioned a love word even if the face dropped it" in {
    val zone = ZoneId.of("Asia/Shanghai")
    val sleep = ZonedDateTime.of(2026, 12, 22, 2, 4, 0, 0, zone)
    val dayStart = LocalDateTime.of(2026, 12, 21, 2, 0)
    val chat = ChatInfo(MessageType.GROUP, 713201079L)
    val ticketCard = ChatTopicCardRecord(
      id = 15L,
      chatType = MessageType.GROUP,
      chatId = chat.chatId,
      title = "mayaru长途飞行、机票与旅行计划讨论",
      summary = "大家在聊机票和行程",
      messageCount = 4,
      firstMsgId = 100L,
      lastMsgId = 110L,
      startedAt = dayStart.plusHours(16),
      lastActiveAt = dayStart.plusHours(16).plusMinutes(10),
      updatedAt = dayStart.plusHours(16).plusMinutes(10),
    )
    val loveRec = BotPreferenceRecord(
      id = 1L,
      topic = "酱香饼",
      valence = 80,
      engagement = 50,
      lastTriggeredAt = dayStart,
      updatedAt = dayStart,
    )
    val topicPool = new ChatTopicCardPool(null) {
      override def listRecentForMerge(
        c: ChatInfo,
        since: LocalDateTime,
        limit: Int,
      ): Task[Seq[ChatTopicCardRecord]] =
        ZIO.succeed(Seq(ticketCard))
    }
    val messages = new MessagePool(null) {
      override def listGroupInWindow(
        groupId: Long,
        since: LocalDateTime,
        until: LocalDateTime,
      ): Task[Seq[MessageRecord]] =
        ZIO.succeed(
          Seq(
            MessageRecord(
              id = 1L,
              message = "五月回来记得带酱香饼给我呀",
              messageId = 105L,
              messageType = MessageType.GROUP,
              groupId = chat.chatId,
              timestamp = LocalDateTime.of(2026, 12, 21, 18, 3),
            ),
          ),
        )
    }
    val preference = new PreferenceMemoryService(cfg = () => stubCfg()) {
      override def matchForText(
        text: String,
        topicEmbedding: Option[Array[Float]],
        limit: Int,
      ): List[PreferenceMatch] =
        if (text.contains("酱香饼")) List(PreferenceMatch(loveRec, 1.0, byKeyword = true))
        else Nil
      override def loveKeywords(): List[String] = List("酱香饼")
    }
    val svc = new DreamTopicPickService(
      topicPool = topicPool,
      messages = messages,
      preference = preference,
      cfg = () => stubCfg(),
    )
    val picked = TestSupport.runZio(svc.pickDreamTopics(Seq(chat), Some(sleep)))
    picked.map(_.cardId) shouldBe List(15L)
    picked.head.summary should include("酱香饼")
  }
}
