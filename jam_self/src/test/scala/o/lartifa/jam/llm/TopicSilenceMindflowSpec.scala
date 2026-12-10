package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.cool.qq.CoolQQLoader
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, GateSettings, ReplyGate, TopicShiftSilence}
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferenceSettings}
import o.lartifa.jam.llm.memory.social.{SocialMemoryService, SocialSettings}
import o.lartifa.jam.llm.memory.topic_card.{TopicCardBuffer, TopicCardMemoryEngine, TopicCardSettings}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.tasks.ChangeRespFrequency
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.{BotPreferencePool, ChatTopicCardPool, JamContext, SocialMemoryPool}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Task, ZIO}
import zio.blocks.sql.zio.TransactorZIO
import zio.blocks.sql.*

import java.time.{LocalDateTime, ZoneId}
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.jdk.CollectionConverters.*

class TopicSilenceMindflowSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  override def beforeAll(): Unit = {
    if (JamContext.loggerFactory.get() == null) {
      JamContext.loggerFactory.set(CoolQQLoader.createLoggerFactory())
    }
  }





  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
    new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        2L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(
        flag: String,
        requestType: String,
        approve: Boolean,
        reason: String,
      ): Unit = ()
    }

  private def alwaysOpenGate: ReplyGate = new ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((2, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "测试角色",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
      maxTokens = 64,
      lullMs = 0L,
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
      autoDream = false,
      dreamContextSize = 12,
      burstMs = 0L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
      echoFollowEnabled = false,
      interjectionBudgetEnabled = false,
      replyGate = GateSettings(
        cooldownMs = 0L,
        maxRepliesPerMin = 10,
        topicShiftQuietMessages = 3,
        topicShiftQuietMs = 45_000L,
      ),
    )

  private def stubClient(cfg: LLMChatConfig, replyBody: String): OpenAiChatClient =
    new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = ZIO.succeed(replyBody)
    }

  "ChatFallbackService 换题静默" should "旁听前两条静默、第 3 条放行，且 @ 立刻破静默" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val silence = TestSupport.runZio(TopicShiftSilence.make)
    val cfg = baseConfig
    val chat = ChatInfo("group", 9801L)
    val observed = new AtomicInteger(0)
    val memory = new MemoryEngine {
      def dialogueContextSize: Int = 6
      def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
        ZIO.succeed(MemoryPromptBits())
      def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
        ZIO.unit
      override def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] =
        ZIO.succeed { observed.incrementAndGet(); () }
    }
    val service = new ChatFallbackService(
      client = stubClient(cfg, "接一句"),
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => memory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "果酱",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      topicShiftSilence = silence,
    )

    // 模拟拆出新话题卡后进入静默
    TestSupport.runZio(silence.arm(chat.serialize, "新话题", System.currentTimeMillis()))

    // 第 1、2 条普通群消息：静默跳过
    TestSupport.runZio(
      service.maybeReply(TestSupport.makeGroupMsg(1L, "聊新话题一", 10L, 9801L, out, nickname = Some(s"群友${10L}"))) *>
        service.maybeReply(TestSupport.makeGroupMsg(2L, "聊新话题二", 11L, 9801L, out, nickname = Some(s"群友${11L}"))) *>
        ZIO.sleep(Duration.fromMillis(60)),
    )
    sent.asScala.toList shouldBe Nil

    // 第 3 条普通群消息：达到 3 条先到阈值，解除静默并开口
    TestSupport.runZio {
      service.maybeReply(TestSupport.makeGroupMsg(3L, "聊新话题三", 12L, 9801L, out, nickname = Some(s"群友${12L}"))) *>
        TestSupport.awaitUntil(sent.size() >= 1)
    }
    sent.asScala.toList shouldBe List("接一句")

    // 再 arm 一次，验证 @ 立刻破静默且不被拦
    sent.clear()
    TestSupport.runZio(silence.arm(chat.serialize, "又一个新话题", System.currentTimeMillis()))
    TestSupport.runZio {
      service.maybeReply(TestSupport.makeGroupMsg(4L, "[CQ:at,qq=9] 果酱在吗", 10L, 9801L, out, nickname = Some(s"群友${10L}"))) *>
        TestSupport.awaitUntil(sent.size() >= 1)
    }
    sent.asScala.toList shouldBe List("接一句")
    TestSupport.runZio(silence.current(chat.serialize)) shouldBe None
    observed.get() should be >= 4
  }

  "ChatFallbackService reply_frequency" should "只挡普通 LLM 开口、仍跑旁听，且不挡 @ 立刻回" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val observed = new AtomicInteger(0)
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(replyFrequency = 30)
    val roll = new AtomicInteger(80)
    val memory = new MemoryEngine {
      def dialogueContextSize: Int = 6
      def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
        ZIO.succeed(MemoryPromptBits())
      def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
        ZIO.unit
      override def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] =
        ZIO.succeed { observed.incrementAndGet(); () }
    }
    val service = new ChatFallbackService(
      client = stubClient(cfg, "开口了"),
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => memory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed { judgeCalls.incrementAndGet(); Verdict.Short },
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "果酱",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      topicShiftSilence = TestSupport.runZio(TopicShiftSilence.make),
      effectiveFrequency = identity,
      nextPercent = () => roll.get(),
    )

    // 抽签 80 >= 30：普通闲聊跳过，但旁听仍跑
    TestSupport.runZio {
      service.maybeReply(TestSupport.makeGroupMsg(10L, "今天吃啥", 10L, 9802L, out, nickname = Some(s"群友${10L}"))) *>
        TestSupport.awaitUntil(observed.get() >= 1) *>
        ZIO.sleep(Duration.fromMillis(40))
    }
    sent.asScala.toList shouldBe Nil
    judgeCalls.get() shouldBe 0
    observed.get() shouldBe 1

    // @ 触发：即使频率只有 30（甚至 0）也直接放行
    TestSupport.runZio {
      service.maybeReply(TestSupport.makeGroupMsg(11L, "[CQ:at,qq=9] 吃啥", 10L, 9802L, out, nickname = Some(s"群友${10L}"))) *>
        TestSupport.awaitUntil(sent.size() >= 1)
    }
    sent.asScala.toList shouldBe List("开口了")

    // 抽签 10 < 30：普通闲聊放行
    roll.set(10)
    TestSupport.runZio {
      service.maybeReply(TestSupport.makeGroupMsg(12L, "我也想吃", 11L, 9802L, out, nickname = Some(s"群友${11L}"))) *>
        TestSupport.awaitUntil(sent.size() >= 2)
    }
    sent.asScala.toList shouldBe List("开口了", "开口了")
  }

  "TopicCardMemoryEngine" should "在人类拆新卡时 arm 换题静默，并按喜好+热度输出软门槛文案" in {
    Class.forName("org.h2.Driver")
    val hCfg = new HikariConfig()
    hCfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-mindflow-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    hCfg.setDriverClassName("org.h2.Driver")
    val ds = new HikariDataSource(hCfg)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
        st.execute(
          """CREATE TABLE chat_topic_cards (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR NOT NULL,
            |  chat_id BIGINT NOT NULL,
            |  title VARCHAR(120) NOT NULL,
            |  summary TEXT NOT NULL,
            |  participants TEXT NOT NULL DEFAULT '',
            |  message_count INT NOT NULL DEFAULT 1,
            |  first_msg_id BIGINT NOT NULL DEFAULT 0,
            |  last_msg_id BIGINT NOT NULL DEFAULT 0,
            |  started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            |  last_active_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
            |  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE bot_preferences (
            |  id BIGSERIAL PRIMARY KEY,
            |  topic VARCHAR(80) DEFAULT '' NOT NULL,
            |  topic_key VARCHAR(80) DEFAULT '' NOT NULL,
            |  keywords TEXT DEFAULT '' NOT NULL,
            |  valence INT DEFAULT 0 NOT NULL,
            |  engagement INT DEFAULT 0 NOT NULL,
            |  reason VARCHAR(120) DEFAULT '' NOT NULL,
            |  origin VARCHAR(16) DEFAULT 'learned' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'active' NOT NULL,
            |  suppress_until TIMESTAMP,
            |  mention_count INT DEFAULT 0 NOT NULL,
            |  last_triggered_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  CONSTRAINT bot_preferences_topic_key_uid UNIQUE (topic_key)
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()

      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      val tPool = new ChatTopicCardPool(xa)
      val prefPool = new BotPreferencePool(xa)
      val socialPool = new SocialMemoryPool(xa) {
        override def getProfile(qqId: Long): Task[Option[o.lartifa.jam.database.SocialProfileRecord]] =
          ZIO.succeed(None)
      }
      val silence = TestSupport.runZio(TopicShiftSilence.make)
      val now = LocalDateTime.of(2026, 12, 9, 18, 0)
      val clock = new AtomicLong(now.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli)
      val appCfg = baseConfig.copy(
        reflectApiKey = "sk-reflect",
        topicCard = TopicCardSettings(
          batchSize = 2,
          batchIdleMs = 60_000L,
          social = SocialSettings(enabled = false),
          preference = PreferenceSettings(enabled = true),
          netSense = o.lartifa.jam.llm.memory.net_sense.NetSenseSettings(enabled = false),
        ),
      )
      val reflectResponse = new java.util.concurrent.atomic.AtomicReference(
        """[{"op":"create","title":"机械键盘","summary":"群友在聊轴体","participants":["甲"],"message_count":2}]""",
      )
      val stubChat = new OpenAiChatClient(() => appCfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] = ZIO.succeed(reflectResponse.get())
      }
      val prefSvc = new PreferenceMemoryService(
        pool = prefPool,
        socialPool = socialPool,
        chatClient = stubChat,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
      )
      TestSupport.runZio(prefSvc.addMaster("无感", "香菜", "平时不怎么吃"))
      TestSupport.runZio(prefSvc.addMaster("喜欢", "红茶", "爱喝"))

      val engine = new TopicCardMemoryEngine(
        pool = tPool,
        chatClient = stubChat,
        buffer = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer())),
        social = new SocialMemoryService(
          pool = socialPool,
          topicPool = tPool,
          chatClient = stubChat,
          cfg = () => appCfg,
          groupMembersLookup = _ => ZIO.succeed(Nil),
        ),
        preference = prefSvc,
        netSense = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(
          chatClient = stubChat,
          cfg = () => appCfg,
        ),
        socialPool = socialPool,
        cfg = () => appCfg,
        nowMs = () => clock.get(),
        topicShiftSilence = silence,
      )
      val chat = ChatInfo("group", 9803L)

      // 1. 人类发言冲刷 CreateCard → 自动 arm 换题静默
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(1L, "聊机械键盘吗", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")), "聊机械键盘吗"))
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(2L, "茶轴还是红轴", 1002L, 9803L, null, nickname = Some(s"群友${1002L}")), "茶轴还是红轴"))
      TestSupport.runZio(silence.current(chat.serialize)).map(_.topicTitle) shouldBe Some("机械键盘")

      // 2. 无偏好命中 → 保持中性，不再错误劝退
      val neutralHint = TestSupport.runZio(
        engine.buildJudgeHint(
          chat,
          TestSupport.makeGroupMsg(3L, "红轴声音怎样", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")),
          recentLines = Nil,
          currentText = "红轴声音怎样",
        ),
      )
      neutralHint should include("刚起了个话头")
      neutralHint should not include "不在你偏好的范围里"
      neutralHint should not include "优先不回"

      // 3. 命中无感喜好 → 劝退硬插
      val boredHint = TestSupport.runZio(
        engine.buildJudgeHint(
          chat,
          TestSupport.makeGroupMsg(4L, "香菜味键盘帽", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")),
          recentLines = Nil,
          currentText = "香菜味键盘帽",
        ),
      )
      boredHint should include("香菜")
      boredHint should include("不要硬插")

      // 4. 命中喜欢喜好 → 不带劝退文案
      val loveHint = TestSupport.runZio(
        engine.buildJudgeHint(
          chat,
          TestSupport.makeGroupMsg(5L, "红茶配键盘", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")),
          recentLines = Nil,
          currentText = "红茶配键盘",
        ),
      )
      loveHint should include("红茶")
      loveHint should not include "不在你偏好的范围里"

      // 5. 同卡 update 及紧邻并发新卡均不重新 arm 静默
      TestSupport.runZio(silence.breakSilence(chat.serialize))
      val cards = TestSupport.runZio(tPool.listLatest(chat, 5))
      val cardId = cards.head.id
      reflectResponse.set(
        s"""[{"op":"update","id":$cardId,"title":"机械键盘","summary":"继续聊红轴","participants":["甲","乙"],"message_count":2}]""",
      )
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(6L, "我还是选红轴", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")), "我还是选红轴"))
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(7L, "确实顺手", 1002L, 9803L, null, nickname = Some(s"群友${1002L}")), "确实顺手"))
      TestSupport.runZio(silence.current(chat.serialize)) shouldBe None

      // 1 条杂句新建卡不静默
      reflectResponse.set(
        """[{"op":"create","title":"单条杂句","summary":"随口一句","participants":["甲"],"message_count":1}]""",
      )
      clock.addAndGet(5 * 60_000L)
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(8L, "我去拿个快递", 1001L, 9803L, null, nickname = Some(s"群友${1001L}")), "我去拿个快递"))
      TestSupport.runZio(engine.observeIncoming(TestSupport.makeGroupMsg(9L, "顺便买瓶水", 1002L, 9803L, null, nickname = Some(s"群友${1002L}")), "顺便买瓶水"))
      TestSupport.runZio(silence.current(chat.serialize)) shouldBe None
    } finally ds.close()
  }

  "LLMReplyFrequency & ChangeRespFrequency" should "支持生物钟临时覆写并在重读配置后恢复" in {
    try {
      LLMReplyFrequency.clearOverride()
      LLMReplyFrequency.effective(35) shouldBe 35
      val notified = new AtomicInteger(0)
      TestSupport.runZio(new ChangeRespFrequency(100, _ => notified.incrementAndGet()).run())
      LLMReplyFrequency.effective(35) shouldBe 100
      LLMReplyFrequency.clearOverride()
      LLMReplyFrequency.effective(35) shouldBe 35
      LLMReplyFrequency.effective(-5) shouldBe 0
      LLMReplyFrequency.effective(150) shouldBe 100
    } finally {
      LLMReplyFrequency.clearOverride()
    }
  }
}
