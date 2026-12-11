package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.cool.qq.CoolQQLoader
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferenceSettings}
import o.lartifa.jam.llm.memory.topic_card.{
  DreamTopicPickService,
  IncomingLine,
  TopicCardMemoryEngine,
  TopicCardSettings,
}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.{
  ChatDebouncer,
  ChatFallbackService,
  ChatPromptBuilder,
  LLMChatConfig,
  LLMDreamService,
  OpenAiChatClient,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.{GroupMemberInfo, OutboundGateway}
import o.lartifa.jam.pool.{
  ChatTopicCardPool,
  JamContext,
  SocialMemoryPool,
}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import zio.blocks.sql.SqlDialect
import _root_.zio.{Duration, Runtime, Task, Unsafe, ZIO}

import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class TopicCardSocialIntegrationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  override def beforeAll(): Unit = {
    if (JamContext.loggerFactory.get() == null) {
      JamContext.loggerFactory.set(CoolQQLoader.createLoggerFactory())
    }
  }




  private def baseCfg(socialEnabled: Boolean): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "测试人设",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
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







      autoDream = false,
      dreamContextSize = 12,
      burstMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 120000L,
      topicCard = TopicCardSettings(
        batchSize = 8,
        batchIdleMs = 60_000L,
        social = SocialSettings(enabled = socialEnabled, maxPromptChars = 400),
        preference = PreferenceSettings(enabled = false),
        netSense = o.lartifa.jam.llm.memory.net_sense.NetSenseSettings(enabled = false),
      ),
    )

  private def groupMsg(
    id: Long,
    text: String,
    sender: Long,
    groupId: Long,
    out: OutboundGateway = null.asInstanceOf[OutboundGateway],
  ): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = sender,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender, nickname = Some(s"用户$sender")),
      outbound = out,
    )

  private def withSocialEngine[A](body: (TopicCardMemoryEngine, SocialMemoryPool, ChatInfo) => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-social-int-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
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
          """CREATE TABLE social_profiles (
            |  qq_id BIGINT PRIMARY KEY,
            |  preferred_name VARCHAR(80) DEFAULT '' NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  familiarity INT DEFAULT 10 NOT NULL,
            |  affinity INT DEFAULT 0 NOT NULL,
            |  stance VARCHAR(160) DEFAULT '' NOT NULL,
            |  stance_source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  interaction_count INT DEFAULT 0 NOT NULL,
            |  last_seen_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_profile_facts (
            |  id BIGSERIAL PRIMARY KEY,
            |  qq_id BIGINT NOT NULL,
            |  kind VARCHAR(16) DEFAULT 'preference' NOT NULL,
            |  content TEXT DEFAULT '' NOT NULL,
            |  source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'active' NOT NULL,
            |  suppress_until TIMESTAMP,
            |  last_confirmed_at TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP NOT NULL,
            |  scope VARCHAR(16) DEFAULT 'global' NOT NULL,
            |  source_chat VARCHAR(64) DEFAULT '' NOT NULL
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_relations (
            |  id BIGSERIAL PRIMARY KEY,
            |  user_a BIGINT NOT NULL,
            |  user_b BIGINT NOT NULL,
            |  relation VARCHAR(200) DEFAULT '' NOT NULL,
            |  evidence_count INT DEFAULT 1 NOT NULL,
            |  source VARCHAR(16) DEFAULT 'auto' NOT NULL,
            |  last_seen_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  scope VARCHAR(16) DEFAULT 'chat' NOT NULL,
            |  source_chat VARCHAR(64) DEFAULT '' NOT NULL,
            |  seen_chats TEXT DEFAULT '' NOT NULL,
            |  CONSTRAINT social_relations_pair_uid UNIQUE (user_a, user_b)
            |)""".stripMargin,
        )
        st.execute(
          """CREATE TABLE social_pending_profiles (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR(16) NOT NULL,
            |  chat_id BIGINT NOT NULL,
            |  name VARCHAR(80) NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  facts TEXT DEFAULT '' NOT NULL,
            |  introducer_qq BIGINT DEFAULT 0 NOT NULL,
            |  relation_hint VARCHAR(200) DEFAULT '' NOT NULL,
            |  status VARCHAR(16) DEFAULT 'pending' NOT NULL,
            |  claimed_qq BIGINT,
            |  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      val topicPool = new ChatTopicCardPool(xa)
      val socialPool = new SocialMemoryPool(xa)
      val appCfg = baseCfg(socialEnabled = true)
      val noHttpClient = new OpenAiChatClient(() => appCfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] =
          ZIO.fail(new IllegalStateException("测试禁止发起真实 HTTP 请求"))
      }
      val social = new SocialMemoryService(
        pool = socialPool,
        topicPool = topicPool,
        chatClient = noHttpClient,
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
        groupMembersLookup = _ => ZIO.succeed(Nil),
        botSelfId = () => 9L,
        botName = () => "艾尔菲斯",
        masterIds = () => Set(1L),
      )
      val preference = new PreferenceMemoryService(
        chatClient = noHttpClient,
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
      )
      val netSense = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(
        chatClient = noHttpClient,
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
      )
      val engine = new TopicCardMemoryEngine(
        pool = topicPool,
        chatClient = noHttpClient,
        social = social,
        preference = preference,
        netSense = netSense,
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
      )
      body(engine, socialPool, ChatInfo("group", 88L))
    } finally ds.close()
  }

  "TopicCardMemoryEngine" should "declare handlesSocialMemory and inject seat map into prompt bits" in {
    withSocialEngine { (engine, socialPool, chat) =>
      engine.handlesSocialMemory shouldBe true
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      TestSupport.runZio(socialPool.touchSpeaker(1001L, "喵君", now))
      TestSupport.runZio(socialPool.addMasterFact(1001L, "喜欢猫", "preference"))
      TestSupport.runZio(socialPool.setMasterStance(1001L, "说话随便"))

      val event = groupMsg(1L, "在吗", 1001L, chat.chatId)
      val bits = TestSupport.runZio(engine.loadForPrompt(chat, event, recentLines = Nil, currentText = "在吗", history = Nil))
      bits.socialMemory.get should include("喵君")
      bits.socialMemory.get should include("喜欢猫")
      bits.socialMemory.get should not include "1001"
      bits.socialHeaderOverride shouldBe Some(SocialPromptFormatter.DefaultHeader)

      val built = ChatPromptBuilder.build(
        persona = "测试人设",
        history = Nil,
        current = event,
        botSelfId = 9L,
        personNote = bits.socialMemory,
        personHeaderOverride = bits.socialHeaderOverride,
      )
      built.system should include("在场的人与他们之间的关系")
      built.system should include("喵君")
    }
  }

  "ChatFallbackService" should "inject social memory bits without old person notes" in {
    val capturedPrompts = new CopyOnWriteArrayList[String]()
    val sent = new CopyOnWriteArrayList[String]()

    val socialEngine: MemoryEngine = new MemoryEngine {
      override def handlesSocialMemory: Boolean = true
      def dialogueContextSize: Int = 6
      def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
        ZIO.succeed(
          MemoryPromptBits(
            socialMemory = Some("当前说话人：喵君（熟人，态度平常）"),
            socialHeaderOverride = Some(SocialPromptFormatter.DefaultHeader),
          ),
        )
      def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
    }

    val alwaysOpenGate: ReplyGate = new ReplyGate {
      def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
      def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
      def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
      def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
      def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
      def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
      def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
    }

    val out = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        2L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }

    val cfg = baseCfg(socialEnabled = true)
    val client = new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = {
        capturedPrompts.add(system)
        ZIO.succeed("嗯在的。")
      }
    }

    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => socialEngine,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "果酱",
      recentHistory = (_, _) => ZIO.succeed(Seq.empty),
      lookupMessageById = _ => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
    )

    val event = groupMsg(77L, "[CQ:at,qq=9] 在吗", 1001L, 66L, out)
    TestSupport.runZio(service.maybeReply(event))
    TestSupport.runZio(TestSupport.awaitUntil(!sent.isEmpty))

    sent.isEmpty shouldBe false
    capturedPrompts.stream().anyMatch(_.contains("喵君")) shouldBe true
    capturedPrompts.stream().anyMatch(_.contains("旧人物笔记不该出现")) shouldBe false
  }

  "SocialMemoryService.observeBatch" should "exclude bot lines from allowed qqIds while keeping bot reply as context" in {
    withSocialEngine { (_, socialPool, _) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val seenUserPrompts = new CopyOnWriteArrayList[String]()
      val stubClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] = {
          seenUserPrompts.add(user)
          ZIO.succeed(
            """{"profiles":[{"qq_id":9,"preferred_name":"果酱","familiarity_delta":5},{"qq_id":1001,"preferred_name":"喵君","familiarity_delta":4}],"relations":[{"user_a":9,"user_b":1001,"relation":"主仆"}]}""",
          )
        }
      }
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null),
        chatClient = stubClient,
        cfg = () => cfg,
      )
      val batch = List(
        IncomingLine(1L, 1001L, "喵君", "今天写了一天代码", 1000L, isBot = false),
        IncomingLine(2L, 9L, "你", "辛苦啦早点休息", 1001L, isBot = true),
      )
      TestSupport.runZio(svc.observeBatch(batch))

      TestSupport.runZio(socialPool.getProfile(9L)) shouldBe None
      TestSupport.runZio(socialPool.listRelationsFor(9L)) shouldBe empty
      TestSupport.runZio(socialPool.getProfile(1001L)).map(_.preferredName) shouldBe Some("喵君")
      seenUserPrompts.get(0) should include("你(机器人)：辛苦啦早点休息")
      seenUserPrompts.get(0) should not include "你(9)"
    }
  }

  "LLMDreamService" should "run social and net-sense nightly maintenance without old person notes" in {
    val socialMaintenanceCalls = new AtomicInteger(0)
    val netSenseMaintenanceCalls = new AtomicInteger(0)
    val cfg = baseCfg(socialEnabled = true).copy(
      autoDream = true,
      reflectApiKey = "sk-reflect",
    )
    val spySocial = new SocialMemoryService(
      pool = new SocialMemoryPool(null),
      topicPool = new ChatTopicCardPool(null),
      chatClient = new OpenAiChatClient(() => cfg),
      cfg = () => cfg,
    ) {
      override def runNightlyMaintenance(): Task[Unit] =
        ZIO.succeed(socialMaintenanceCalls.incrementAndGet()).unit
    }
    val spyPreference = new PreferenceMemoryService(
      chatClient = new OpenAiChatClient(() => cfg),
      cfg = () => cfg,
    ) {
      override def runNightlyMaintenance(): Task[Unit] = ZIO.unit
    }
    val spyNetSense = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(
      chatClient = new OpenAiChatClient(() => cfg),
      cfg = () => cfg,
    ) {
      override def runNightlyMaintenance(): Task[Unit] =
        ZIO.succeed(netSenseMaintenanceCalls.incrementAndGet()).unit
    }
    val idlePicker = new DreamTopicPickService(cfg = () => cfg) {
      override def pickDreamLines(
        chats: Seq[ChatInfo],
        sleepAt: Option[java.time.ZonedDateTime],
      ): Task[List[String]] = ZIO.succeed(Nil)
    }
    val dream = new LLMDreamService(
      client = new OpenAiChatClient(() => cfg),
      social = spySocial,
      preference = spyPreference,
      netSense = spyNetSense,
      topicPicker = idlePicker,
      cfg = () => cfg,
    )
    TestSupport.runZio(dream.runNightly())
    socialMaintenanceCalls.get() shouldBe 1
    netSenseMaintenanceCalls.get() shouldBe 1

    // 无密钥时仍跑 D 规则夜间，不跑 B 区
    val cfgNoKey = cfg.copy(reflectApiKey = "", autoDream = false)
    val socialNoKey = new AtomicInteger(0)
    val netSenseNoKey = new AtomicInteger(0)
    val dreamNoKey = new LLMDreamService(
      client = new OpenAiChatClient(() => cfgNoKey),
      social = new SocialMemoryService(
        pool = new SocialMemoryPool(null),
        topicPool = new ChatTopicCardPool(null),
        chatClient = new OpenAiChatClient(() => cfgNoKey),
        cfg = () => cfgNoKey,
      ) {
        override def runNightlyMaintenance(): Task[Unit] =
          ZIO.succeed(socialNoKey.incrementAndGet()).unit
      },
      preference = spyPreference,
      netSense = new o.lartifa.jam.llm.memory.net_sense.NetSenseMemoryService(
        chatClient = new OpenAiChatClient(() => cfgNoKey),
        cfg = () => cfgNoKey,
      ) {
        override def runNightlyMaintenance(): Task[Unit] =
          ZIO.succeed(netSenseNoKey.incrementAndGet()).unit
      },
      topicPicker = idlePicker,
      cfg = () => cfgNoKey,
    )
    TestSupport.runZio(dreamNoKey.runNightly())
    socialNoKey.get() shouldBe 0
    netSenseNoKey.get() shouldBe 1
  }

  "SocialMemoryService (non-at introduction)" should "write to silent known friend via alias match and silent group member via unique card match" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      // 老群友 2002 之前发过言，库里已有外号「真葱」；本次批里 2002 沉默
      TestSupport.runZio(socialPool.touchSpeaker(2002L, "真葱", now))
      // 3003 从未发过言，但在群成员列表里唯一叫「青岚」
      val groupMembers = List(
        GroupMemberInfo(userId = 3003L, nickname = "青岚", card = "画师青岚"),
      )
      val seenPrompt = new CopyOnWriteArrayList[String]()
      val stubClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] = {
          seenPrompt.add(user)
          ZIO.succeed(
            """{
              |  "profiles":[
              |    {"qq_id":2002,"facts":[{"kind":"preference","content":"最近迷上摄影"}]},
              |    {"qq_id":3003,"preferred_name":"青岚","facts":[{"kind":"impression","content":"超会画猫"}]}
              |  ],
              |  "relations":[{"user_a":1001,"user_b":3003,"relation":"朋友介绍的画友"}]
              |}""".stripMargin,
          )
        }
      }
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null),
        chatClient = stubClient,
        cfg = () => cfg,
        groupMembersLookup = _ => ZIO.succeed(groupMembers),
      )
      val batch = List(
        IncomingLine(1L, 1001L, "喵君", "介绍下青岚，她超会画猫；对了真葱最近迷上摄影了", 1000L, isBot = false),
      )
      TestSupport.runZio(svc.observeBatch(chat, batch))

      seenPrompt.get(0) should include("2002 真葱")
      seenPrompt.get(0) should include("3003 画师青岚")
      // 本人不在场的听闻锁在本群；用当前会话查看才能读到
      TestSupport.runZio(socialPool.listActiveFactsFor(2002L, chat)).map(_.content) shouldBe List("最近迷上摄影")
      TestSupport.runZio(socialPool.listActiveFactsFor(3003L, chat)).map(_.content) shouldBe List("超会画猫")
      TestSupport.runZio(socialPool.listRelationsFor(3003L, chat)).map(_.relation) shouldBe List("朋友介绍的画友")
      TestSupport.runZio(socialPool.listActiveFactsFor(2002L, ChatInfo("group", 999L))) shouldBe empty
    }
  }

  it should "store unknown introduced person as pending, surface in seat map before claim, and auto-claim on self-intro" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      TestSupport.runZio(socialPool.touchSpeaker(1001L, "喵君", now))
      val stubClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] =
          ZIO.succeed(
            """{
              |  "profiles":[],
              |  "relations":[],
              |  "pending_people":[
              |    {"name":"阿明","aliases":["大猫"],"facts":["超会修电脑"],"introducer_qq":1001,"relation_hint":"大学同学"}
              |  ]
              |}""".stripMargin,
          )
      }
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null) {
          override def listLatest(chat: ChatInfo, limit: Int): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] =
            ZIO.succeed(Nil)
        },
        chatClient = stubClient,
        cfg = () => cfg,
        groupMembersLookup = _ => ZIO.succeed(Nil),
      )
      TestSupport.runZio(
        svc.observeBatch(
          chat,
          List(IncomingLine(1L, 1001L, "喵君", "介绍下我大学同学阿明，外号大猫，超会修电脑", 1000L)),
        ),
      )
      TestSupport.runZio(socialPool.listPending(chat)).map(_.name) shouldBe List("阿明")

      // 认领前：群友问起「大猫」，座位图已经能提示
      val askEvent = groupMsg(2L, "大猫平时干嘛的", 1001L, chat.chatId)
      val seatBeforeClaim = TestSupport.runZio(svc.buildSeatMap(chat, askEvent, Nil, "大猫平时干嘛的")).body.get
      seatBeforeClaim should include("刚听群友提过但还没认出本人")
      seatBeforeClaim should include("阿明（超会修电脑；与喵君：大学同学）")

      // 之后 4004 现身并自报家门「我是大猫」→ 自动认领进正式档案 + 关系边
      val newcomerEvent = groupMsg(3L, "大家好我是大猫", 4004L, chat.chatId)
      TestSupport.runZio(svc.touchIncoming(newcomerEvent))

      TestSupport.runZio(socialPool.listPending(chat)) shouldBe empty
      TestSupport.runZio(socialPool.listActiveFactsFor(4004L, chat)).map(_.content) shouldBe List("超会修电脑")
      TestSupport.runZio(socialPool.listRelationsFor(4004L, chat)).map(_.relation) shouldBe List("大学同学")
    }
  }

  it should "scope fast-lane address as global and impression as chat using real chat context" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val stubClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] =
          ZIO.succeed(
            """{
              |  "profiles":[{
              |    "qq_id":5005,
              |    "facts":[
              |      {"kind":"address","content":"以后叫我阿五"},
              |      {"kind":"impression","content":"今天看起来很累"}
              |    ]
              |  }],
              |  "relations":[]
              |}""".stripMargin,
          )
      }
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null),
        chatClient = stubClient,
        cfg = () => cfg,
      )
      TestSupport.runZio(
        svc.observeFastTurn(
          chat,
          IncomingLine(1L, 5005L, "五号", "以后叫我阿五吧，今天真累", 1000L),
        ),
      )
      TestSupport.runZio(socialPool.listActiveFactsFor(5005L, chat)).map(_.content) should contain allOf (
        "以后叫我阿五",
        "今天看起来很累",
      )
      // 异群与私聊只能看到 global 的称呼，看不到 chat 级的主观印象
      TestSupport.runZio(socialPool.listActiveFactsFor(5005L, ChatInfo("group", 999L))).map(_.content) shouldBe List("以后叫我阿五")
      TestSupport.runZio(socialPool.listActiveFactsFor(5005L, ChatInfo("private", 5005L))).map(_.content) shouldBe List("以后叫我阿五")
    }
  }

  "ChatFallbackService (judge soft hints)" should "attach buildJudgeHint only on non-immediate normal group chat" in {
    val hintCalls = new AtomicInteger(0)
    val seenHints = new CopyOnWriteArrayList[String]()
    val sent = new CopyOnWriteArrayList[String]()

    val engine: MemoryEngine = new MemoryEngine {
      override def handlesSocialMemory: Boolean = true
      def dialogueContextSize: Int = 6
      def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
        ZIO.succeed(MemoryPromptBits())
      def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
      override def buildJudgeHint(
        chat: ChatInfo,
        event: ChatMessage,
        recentLines: Seq[String],
        currentText: String,
      ): Task[String] = {
        hintCalls.incrementAndGet()
        ZIO.succeed("你平时很喜欢「红茶」，看到大家聊这个会更有兴致接话。")
      }
    }

    val alwaysOpenGate: ReplyGate = new ReplyGate {
      def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
      def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
      def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
      def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
      def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
      def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
      def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
    }

    val out = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        2L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }

    val cfg = baseCfg(socialEnabled = true)
    val client = new OpenAiChatClient(() => cfg) {
      override def complete(
        system: String,
        user: String,
        maxTokensOverride: Option[Int],
        webSearch: Boolean,
        images: List[String],
        imageDetail: String,
        reflect: Boolean,
        deepThink: Boolean,
      ): Task[String] = ZIO.succeed("红茶好喝")
    }

    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => engine,
      replyGate = () => alwaysOpenGate,
      replyJudge = { (_, _, silence, _, _) =>
        seenHints.add(silence)
        ZIO.succeed(Verdict.Short)
      },
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "果酱",
      recentHistory = (_, _) => ZIO.succeed(Seq.empty),
      lookupMessageById = _ => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
    )

    // 1. @ 触发走立即路径：绝不调用 buildJudgeHint
    TestSupport.runZio(service.maybeReply(groupMsg(81L, "[CQ:at,qq=9] 喝红茶吗", 1001L, 67L, out)))
    TestSupport.runZio(TestSupport.awaitUntil(sent.size() >= 1))
    hintCalls.get() shouldBe 0
    seenHints.get(0) should not include "红茶"

    // 2. 普通群聊走裁判路径：应注入 buildJudgeHint
    TestSupport.runZio(service.maybeReply(groupMsg(82L, "今天泡了壶红茶", 1002L, 68L, out)))
    TestSupport.runZio(TestSupport.awaitUntil(sent.size() >= 2))
    hintCalls.get() shouldBe 1
    seenHints.get(1) should include("你平时很喜欢「红茶」")
  }

  "TopicCardMemoryEngine.buildJudgeHint" should "combine A topic heat, B speaker tone, and C preference stance" in {
    withSocialEngine { (_, socialPool, chat) =>
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      TestSupport.runZio(socialPool.touchSpeaker(1001L, "喵君", now))
      val hCfg = new HikariConfig()
      hCfg.setJdbcUrl(
        s"jdbc:h2:mem:jam-pref-hint-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      )
      hCfg.setDriverClassName("org.h2.Driver")
      val pds = new HikariDataSource(hCfg)
      try {
        val c = pds.getConnection
        try {
          val st = c.createStatement()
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
        } finally c.close()
        val pxa = TransactorZIO.fromDataSource(pds, SqlDialect.PostgreSQL)
        val prefPool = new o.lartifa.jam.pool.BotPreferencePool(pxa)
        val appCfg = baseCfg(socialEnabled = true).copy(
          topicCard = TopicCardSettings(
            batchSize = 2,
            batchIdleMs = 60_000L,
            social = SocialSettings(enabled = true),
            preference = PreferenceSettings(enabled = true),
            netSense = o.lartifa.jam.llm.memory.net_sense.NetSenseSettings(enabled = false),
          ),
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
          ): Task[String] =
            ZIO.succeed(
              """[{"op":"create","title":"下午喝红茶","summary":"大家在聊红茶","participants":["喵君","你"],"message_count":2}]""",
            )
        }
        val prefSvc = new PreferenceMemoryService(
          pool = prefPool,
          socialPool = socialPool,
          chatClient = stubChat,
          cfg = () => appCfg,
        )
        TestSupport.runZio(prefSvc.syncInnateFromPersona("喜欢的食物：红茶"))
        val tPool = new ChatTopicCardPool(pxa) {
          override def listRecentForMerge(
            chat: ChatInfo,
            since: LocalDateTime,
            limit: Int,
          ): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] = ZIO.succeed(Nil)
          override def insertCard(
            chat: ChatInfo,
            title: String,
            summary: String,
            participants: String,
            messageCount: Int,
            firstMsgId: Long,
            lastMsgId: Long,
            embeddingLiteral: Option[String],
            startedAt: LocalDateTime,
            lastActiveAt: LocalDateTime,
          ): Task[Long] = ZIO.succeed(1L)
        }
        val engine = new TopicCardMemoryEngine(
          pool = tPool,
          chatClient = stubChat,
          buffer = TestSupport.runZio(o.lartifa.jam.llm.memory.topic_card.TopicCardBuffer.make(new ChatDebouncer())),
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
        )
        // 通过公开接口推入 1 条人类消息 + 1 条 Bot 回复（batchSize=2 自动触发 flush），建立 A 区内存快照
        val m1 = groupMsg(1L, "今天下午来泡一壶红茶聊聊", 1001L, chat.chatId)
        TestSupport.runZio(engine.observeIncoming(m1, m1.message))
        TestSupport.runZio(engine.observeAfterReply(m1, m1.message, "好呀我也想喝红茶"))
        val hint = TestSupport.runZio(
          engine.buildJudgeHint(
            chat,
            groupMsg(3L, "红茶配点心真不错", 1001L, chat.chatId),
            recentLines = Nil,
            currentText = "红茶配点心真不错",
          ),
        )
        hint should include("你刚才已经接过话")
        hint should include("喵君")
        hint should include("红茶")
      } finally pds.close()
    }
  }

  "SocialMemoryService (bot self memory without bot turn)" should
    "hard-lock bot preferredName, block peer name as bot alias, and surface master self relation with evidence=1" in {
      withSocialEngine { (_, socialPool, chat) =>
        val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
        TestSupport.runZio(socialPool.touchSpeaker(1001L, "喵君"))
        TestSupport.runZio(socialPool.touchSpeaker(2002L, "花匠"))
        val stubClient = new OpenAiChatClient(() => cfg) {
          override def complete(
            system: String,
            user: String,
            maxTokensOverride: Option[Int],
            webSearch: Boolean,
            images: List[String],
            imageDetail: String,
            reflect: Boolean,
            deepThink: Boolean,
          ): Task[String] =
            ZIO.succeed(
              """{"profiles":[{"qq_id":9,"preferred_name":"花匠","add_aliases":["花匠","小艾"],"familiarity_delta":10,"facts":[{"kind":"impression","content":"会做甜点"}]}],"relations":[{"user_a":9,"user_b":2002,"relation":"师徒"}]}""",
            )
        }
        val emptyTopicPool = new ChatTopicCardPool(null) {
          override def listLatest(
            chat: ChatInfo,
            limit: Int,
          ): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] = ZIO.succeed(Nil)
        }
        val svc = new SocialMemoryService(
          pool = socialPool,
          topicPool = emptyTopicPool,
          chatClient = stubClient,
          cfg = () => cfg,
          groupMembersLookup = _ => ZIO.succeed(Nil),
          botSelfId = () => 9L,
          botName = () => "艾尔菲斯",
          masterIds = () => Set(1001L),
        )
        // 本批没有任何 Bot 发言，只有主人（1001）与群友（2002）发言
        val batch = List(
          IncomingLine(1L, 1001L, "喵君", "花匠是艾尔菲斯的老师，她还会做甜点", 1000L, isBot = false),
          IncomingLine(2L, 2002L, "花匠", "哈哈没错大家也叫她小艾", 1001L, isBot = false),
        )
        TestSupport.runZio(svc.observeBatch(chat, batch))

        val bot = TestSupport.runZio(socialPool.getProfile(9L)).get
        bot.preferredName shouldBe "艾尔菲斯"
        bot.aliases shouldBe "小艾"

        // 主人发言批次写入的自我关系应升为 master + global，即便 evidence_count=1 也能在跨群小饭桌看到
        val otherChat = ChatInfo("group", chat.chatId + 99)
        val seatOpt = TestSupport.runZio(
          svc.buildSeatMap(
            otherChat,
            groupMsg(3L, "花匠今天来了吗", 2002L, otherChat.chatId),
            history = Nil,
            currentText = "花匠今天来了吗",
          ),
        )
        val seat = seatOpt.body.getOrElse("")
        seat should include("关于你自己")
        seat should include("小艾")
        seat should include("会做甜点")
        seat should include("师徒")
      }
    }

  "ChatFallbackService + TopicCardMemoryEngine (stall judge hint)" should
    "inject stall judge hint exactly once without duplication" in {
      withSocialEngine { (engine, _, chat) =>
        val chatKey = chat.serialize
        o.lartifa.jam.llm.TopicStallTracker.shared.noteHuman(chatKey, "电脑太卡了")
        o.lartifa.jam.llm.TopicStallTracker.shared.noteBotReply(chatKey, "你可以先清理下缓存")
        o.lartifa.jam.llm.TopicStallTracker.shared.noteHuman(chatKey, "不用了")
        try {
          val capturedSilence = new CopyOnWriteArrayList[String]()
          val cfg = baseCfg(socialEnabled = true).copy(burstMs = 0L)
          val openGate: ReplyGate = new ReplyGate {
            def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
            def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
            def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
            def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
            def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
            def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
            def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
          }
          val svc = new ChatFallbackService(
            client = new OpenAiChatClient(() => cfg),
            cfg = () => cfg,
            debouncer = new ChatDebouncer(),
            memoryEngine = () => engine,
            replyGate = () => openGate,
            replyJudge = (_, _, silence, _, _) => {
              capturedSilence.add(silence)
              ZIO.succeed(Verdict.Skip)
            },
            sessionAllowed = _ => true,
            thinkEnabled = () => false,
            characterName = () => "艾尔菲斯",
            recentHistory = (_, _) => ZIO.succeed(Seq.empty),
            lookupMessageById = _ => ZIO.succeed(None),
            recordBotReply = (_, _) => ZIO.succeed(true),
            recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
          )
          TestSupport.runZio(svc.maybeReply(groupMsg(901L, "懒得弄了", 1001L, chat.chatId)))
          TestSupport.runZio(TestSupport.awaitUntil(!capturedSilence.isEmpty))
          val silence = capturedSilence.get(0)
          val occurrences = "陷入僵局".r.findAllIn(silence).length
          occurrences shouldBe 1
        } finally {
          // 清理共享 tracker 状态，避免影响其他测试
          o.lartifa.jam.llm.TopicStallTracker.shared.noteBotReply(chatKey, "好吧不折腾了")
        }
      }
    }

  "SocialMemoryService.runNightlyMaintenance" should "consolidate global and per-chat buckets while keeping group impressions isolated" in {
    withSocialEngine { (_, socialPool, groupA) =>
      val groupB = ChatInfo("group", 8888L)
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val now = LocalDateTime.of(2026, 12, 3, 22, 30)
      TestSupport.runZio(socialPool.touchSpeaker(3985L, "马雅茹", now))
      TestSupport.runZio(socialPool.addMasterFact(3985L, "主人手动记下：怕冷", SocialKinds.Preference))
      TestSupport.runZio(
        socialPool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 3985L,
                facts = List(
                  SocialFactDraft(3985L, SocialKinds.Preference, "居家办公、冬天怕冷", scope = SocialKinds.ScopeGlobal),
                  SocialFactDraft(3985L, SocialKinds.Preference, "窝在被炉里五分钟就犯困", scope = SocialKinds.ScopeGlobal),
                  SocialFactDraft(3985L, SocialKinds.Preference, "养了13岁小猫mushroom", scope = SocialKinds.ScopeGlobal),
                  SocialFactDraft(3985L, SocialKinds.Address, "群友也叫她mayaru或玛雅蠕", scope = SocialKinds.ScopeGlobal),
                  // groupA 里有一条与 global 语义重复的 address，外加两条碎 impression
                  SocialFactDraft(3985L, SocialKinds.Address, "网名mayaru群里顺口叫玛雅蠕", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
                  SocialFactDraft(3985L, SocialKinds.Impression, "爱玩中二设定，自称法王手下", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
                  SocialFactDraft(3985L, SocialKinds.Impression, "喜欢自称邪恶的快乐触手", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
                  // groupB 只有 2 条独有 impression，不应被合并进 global 或 groupA
                  SocialFactDraft(3985L, SocialKinds.Impression, "groupB内吐槽某人很严格", scope = SocialKinds.ScopeChat, sourceChat = groupB.serialize),
                  SocialFactDraft(3985L, SocialKinds.Impression, "groupB内开玩笑自称隐士", scope = SocialKinds.ScopeChat, sourceChat = groupB.serialize),
                ),
              ),
            ),
          ),
          cfg.topicCard.social,
          now,
        ),
      )

      val seenPrompts = new CopyOnWriteArrayList[(String, String)]()
      val stubClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] = {
          seenPrompts.add((system, user))
          if (user.contains("待整理全局条目")) {
            ZIO.succeed(
              """{"facts":[
                |{"kind":"preference","content":"居家办公、冬天怕冷，进被炉容易犯困；养了13岁小猫mushroom"},
                |{"kind":"address","content":"群友常叫她 mayaru 或玛雅蠕"}
                |]}""".stripMargin,
            )
          } else {
            // groupA：省掉已被全局覆盖的 address，把两条碎 impression 合成 1 条
            ZIO.succeed(
              """{"facts":[
                |{"kind":"impression","content":"爱玩中二设定，常自称快乐触手或法王手下"}
                |]}""".stripMargin,
            )
          }
        }
      }
      // 必须与上面写入事实的 now 对齐；否则墙钟一过印象闲置天数，夜间整理会先清掉素材再压缩
      val fixedNowMs =
        now.atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null),
        chatClient = stubClient,
        cfg = () => cfg,
        nowMs = () => fixedNowMs,
      )

      TestSupport.runZio(svc.runNightlyMaintenance())

      // 1) global 阶段看不到任何 groupA / groupB 的 impression
      val captured = seenPrompts.toArray.toList.map(_.asInstanceOf[(String, String)])
      val globalCall = captured.find(_._2.contains("待整理全局条目")).get
      globalCall._2 should not include "中二设定"
      globalCall._2 should not include "groupB"

      // 2) groupA 阶段只看到 global（只读）和 groupA，不会看到 groupB
      val groupACall = captured.find(_._2.contains(groupA.serialize)).get
      groupACall._2 should not include "groupB"

      // 3) 私聊 / groupB 看不到 groupA 的小圈子 impression，只能看到精简后的 global + master + 各自群
      val dmFacts = TestSupport.runZio(socialPool.listActiveFactsFor(3985L, ChatInfo("private", 3985L))).map(_.content)
      dmFacts should contain("主人手动记下：怕冷")
      dmFacts should contain("居家办公、冬天怕冷，进被炉容易犯困；养了13岁小猫mushroom")
      dmFacts should not contain "爱玩中二设定，常自称快乐触手或法王手下"
      dmFacts should not contain "groupB内吐槽某人很严格"

      val groupAFacts = TestSupport.runZio(socialPool.listActiveFactsFor(3985L, groupA)).map(_.content)
      groupAFacts should contain("爱玩中二设定，常自称快乐触手或法王手下")
      groupAFacts should not contain "网名mayaru群里顺口叫玛雅蠕"
      groupAFacts should not contain "groupB内吐槽某人很严格"

      val groupBFacts = TestSupport.runZio(socialPool.listActiveFactsFor(3985L, groupB)).map(_.content)
      groupBFacts should contain allOf ("groupB内吐槽某人很严格", "groupB内开玩笑自称隐士")
      groupBFacts should not contain "爱玩中二设定，常自称快乐触手或法王手下"
    }
  }

  it should "inject OpenPickKnown rosterHint from chat evidence without loading group members" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true)
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      val memberCalls = new AtomicInteger(0)
      TestSupport.runZio(socialPool.touchSpeaker(1001L, "喵君", now))
      TestSupport.runZio(socialPool.touchSpeaker(2002L, "花匠", now))
      TestSupport.runZio(socialPool.touchSpeaker(3003L, "真葱", now))
      TestSupport.runZio(
        socialPool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 1001L,
                preferredName = Some("喵君"),
                facts = List(
                  SocialFactDraft(
                    qqId = 1001L,
                    kind = SocialKinds.Impression,
                    content = "本群爱插科打诨",
                    scope = SocialKinds.ScopeChat,
                    sourceChat = chat.serialize,
                  ),
                ),
              ),
              SocialProfileDelta(
                qqId = 2002L,
                preferredName = Some("花匠"),
                facts = List(
                  SocialFactDraft(
                    qqId = 2002L,
                    kind = SocialKinds.Impression,
                    content = "本群爱养花",
                    scope = SocialKinds.ScopeChat,
                    sourceChat = chat.serialize,
                  ),
                ),
              ),
              // 仅全局证据：开放挑人不应纳入
              SocialProfileDelta(
                qqId = 3003L,
                preferredName = Some("真葱"),
                facts = List(
                  SocialFactDraft(
                    qqId = 3003L,
                    kind = SocialKinds.Preference,
                    content = "喜欢香菜",
                    scope = SocialKinds.ScopeGlobal,
                  ),
                ),
              ),
            ),
          ),
          SocialSettings(enabled = true),
          now,
        ),
      )
      val svc = new SocialMemoryService(
        pool = socialPool,
        topicPool = new ChatTopicCardPool(null) {
          override def listLatest(chat: ChatInfo, limit: Int): Task[Seq[o.lartifa.jam.database.ChatTopicCardRecord]] =
            ZIO.succeed(Nil)
        },
        chatClient = new OpenAiChatClient(() => cfg) {
          override def complete(
            system: String,
            user: String,
            maxTokensOverride: Option[Int],
            webSearch: Boolean,
            images: List[String],
            imageDetail: String,
            reflect: Boolean,
            deepThink: Boolean,
          ): Task[String] =
            ZIO.fail(new IllegalStateException("测试禁止发起真实 HTTP 请求"))
        },
        cfg = () => cfg,
        groupMembersLookup = _ => {
          memberCalls.incrementAndGet()
          ZIO.succeed(
            List(
              GroupMemberInfo(userId = 1001L, nickname = "喵君", card = ""),
              GroupMemberInfo(userId = 2002L, nickname = "花匠", card = ""),
              GroupMemberInfo(userId = 3003L, nickname = "真葱", card = ""),
              GroupMemberInfo(userId = 9999L, nickname = "路人甲", card = ""),
            ),
          )
        },
        botSelfId = () => 9L,
        botName = () => "艾尔菲斯",
      )

      val openEvent = groupMsg(10L, "群里你最喜欢谁", 1001L, chat.chatId)
      val openSeat = TestSupport.runZio(svc.buildSeatMap(chat, openEvent, Nil, "群里你最喜欢谁")).body.get
      openSeat should include("本群认识人候选")
      openSeat should include("喵君")
      openSeat should include("花匠")
      openSeat should not include "真葱"
      openSeat should not include "路人甲"
      memberCalls.get() shouldBe 0

      // 空池：别群说话，本群无 chat 域证据
      val otherChat = ChatInfo("group", 999L)
      val emptyEvent = groupMsg(11L, "群里谁最烦", 1001L, otherChat.chatId)
      val emptySeat = TestSupport.runZio(svc.buildSeatMap(otherChat, emptyEvent, Nil, "群里谁最烦")).body.get
      emptySeat should include("本群还没记下几个")
      memberCalls.get() shouldBe 0

      // 已具名：句中解析到第三人，不注入开放全池
      val namedEvent = groupMsg(12L, "群里谁最烦真葱", 1001L, chat.chatId)
      val namedSeat = TestSupport.runZio(svc.buildSeatMap(chat, namedEvent, Nil, "群里谁最烦真葱")).body.get
      namedSeat should not include "本群认识人候选"
      namedSeat should not include "本群还没记下几个"
      memberCalls.get() shouldBe 0

      // ListKnown 仍可拉成员表，且与 OpenPick 不抢答
      val listEvent = groupMsg(13L, "群里都有谁", 1001L, chat.chatId)
      val listSeat = TestSupport.runZio(svc.buildSeatMap(chat, listEvent, Nil, "群里都有谁")).body.get
      listSeat should include("你在本群认识")
      memberCalls.get() should be > 0
    }
  }
}
