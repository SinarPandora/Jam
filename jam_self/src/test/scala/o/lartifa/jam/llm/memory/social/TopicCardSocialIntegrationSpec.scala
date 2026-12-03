package o.lartifa.jam.llm.memory.social

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.cool.qq.CoolQQLoader
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferenceSettings}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardMemoryEngine, TopicCardSettings}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.{
  ChatDebouncer,
  ChatFallbackService,
  ChatPromptBuilder,
  LlmChatConfig,
  LlmDreamService,
  OpenAiChatClient,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.{GroupMemberInfo, OutboundGateway}
import o.lartifa.jam.pool.{
  ChatEventSummaryPool,
  ChatTopicCardPool,
  JamContext,
  PersonNotesPool,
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

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def awaitUntil(cond: => Boolean, timeoutMs: Long = 2500L): Task[Unit] = {
    val start = System.currentTimeMillis()
    def loop: Task[Unit] =
      if (cond) ZIO.unit
      else if (System.currentTimeMillis() - start >= timeoutMs) ZIO.unit
      else ZIO.sleep(Duration.fromMillis(10)) *> loop
    loop
  }

  private def baseCfg(socialEnabled: Boolean): LlmChatConfig =
    LlmChatConfig(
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
      useJargon = false,
      expressionSampleSize = 0,
      appendEmoji = false,
      focusGroups = Nil,
      focusContextSize = 0,
      focusCoplan = false,
      embeddingModel = "",
      useVectorExpression = false,
      useVectorEmoji = false,
      vectorMinScore = 0.35,
      autoLearnJargon = false,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoPersonMemory = false,
      personMemoryBatchSize = 6,
      personMemoryBatchMs = 180000,
      autoEventMemory = false,
      eventMemoryBatchSize = 8,
      eventMemoryBatchMs = 300000,
      eventMemoryInjectLimit = 0,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "topic_card",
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
      val social = new SocialMemoryService(
        pool = socialPool,
        topicPool = topicPool,
        chatClient = new OpenAiChatClient(() => appCfg),
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
        groupMembersLookup = _ => ZIO.succeed(Nil),
      )
      val preference = new PreferenceMemoryService(
        chatClient = new OpenAiChatClient(() => appCfg),
        cfg = () => appCfg,
        nowMs = () => LocalDateTime.of(2026, 12, 3, 15, 0)
          .atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli,
      )
      val engine = new TopicCardMemoryEngine(
        pool = topicPool,
        chatClient = new OpenAiChatClient(() => appCfg),
        social = social,
        preference = preference,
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
      run(socialPool.touchSpeaker(1001L, "喵君", now))
      run(socialPool.addMasterFact(1001L, "喜欢猫", "preference"))
      run(socialPool.setMasterStance(1001L, "说话随便"))

      val event = groupMsg(1L, "在吗", 1001L, chat.chatId)
      val bits = run(engine.loadForPrompt(chat, event, recentLines = Nil, currentText = "在吗", history = Nil))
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

  "ChatFallbackService" should "skip old person_note lookup and observe when engine handles social memory" in {
    val noteLookups = new AtomicInteger(0)
    val personObserves = new AtomicInteger(0)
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
      personNoteLookup = { (_, _) =>
        noteLookups.incrementAndGet()
        ZIO.succeed(Some("旧人物笔记不该出现"))
      },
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
      observePersonMemory = { (_, _, _) =>
        personObserves.incrementAndGet()
        ZIO.unit
      },
    )

    val event = groupMsg(77L, "[CQ:at,qq=9] 在吗", 1001L, 66L, out)
    run(service.maybeReply(event))
    run(awaitUntil(!sent.isEmpty))

    noteLookups.get() shouldBe 0
    personObserves.get() shouldBe 0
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
      run(svc.observeBatch(batch))

      run(socialPool.getProfile(9L)) shouldBe None
      run(socialPool.listRelationsFor(9L)) shouldBe empty
      run(socialPool.getProfile(1001L)).map(_.preferredName) shouldBe Some("喵君")
      seenUserPrompts.get(0) should include("你(机器人)：辛苦啦早点休息")
      seenUserPrompts.get(0) should not include "你(9)"
    }
  }

  "LlmDreamService" should "run social nightly maintenance and skip old person_note in topic_card mode" in {
    val oldNoteCalls = new AtomicInteger(0)
    val socialMaintenanceCalls = new AtomicInteger(0)
    val cfg = baseCfg(socialEnabled = true).copy(
      autoDream = true,
      reflectApiKey = "sk-reflect",
      memoryEngine = "topic_card",
    )
    val spyNotes = new PersonNotesPool(null) {
      override def collapseAllNearDuplicates(suppressTtlMs: Long): Task[Int] =
        ZIO.succeed(oldNoteCalls.incrementAndGet())
      override def listAllFacts: Task[List[o.lartifa.jam.database.PersonNoteFactRecord]] =
        ZIO.succeed {
          oldNoteCalls.incrementAndGet()
          Nil
        }
    }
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
    val dream = new LlmDreamService(
      client = new OpenAiChatClient(() => cfg),
      eventPool = new ChatEventSummaryPool(null),
      notes = spyNotes,
      social = spySocial,
      preference = spyPreference,
      cfg = () => cfg,
    )
    run(dream.runNightly())
    socialMaintenanceCalls.get() shouldBe 1
    oldNoteCalls.get() shouldBe 0
  }

  "SocialMemoryService (non-at introduction)" should "write to silent known friend via alias match and silent group member via unique card match" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      // 老群友 2002 之前发过言，库里已有外号「真葱」；本次批里 2002 沉默
      run(socialPool.touchSpeaker(2002L, "真葱", now))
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
      run(svc.observeBatch(chat, batch))

      seenPrompt.get(0) should include("2002 真葱")
      seenPrompt.get(0) should include("3003 画师青岚")
      // 本人不在场的听闻锁在本群；用当前会话查看才能读到
      run(socialPool.listActiveFactsFor(2002L, chat)).map(_.content) shouldBe List("最近迷上摄影")
      run(socialPool.listActiveFactsFor(3003L, chat)).map(_.content) shouldBe List("超会画猫")
      run(socialPool.listRelationsFor(3003L, chat)).map(_.relation) shouldBe List("朋友介绍的画友")
      run(socialPool.listActiveFactsFor(2002L, ChatInfo("group", 999L))) shouldBe empty
    }
  }

  it should "store unknown introduced person as pending, surface in seat map before claim, and auto-claim on self-intro" in {
    withSocialEngine { (_, socialPool, chat) =>
      val cfg = baseCfg(socialEnabled = true).copy(reflectApiKey = "sk-reflect")
      val now = LocalDateTime.of(2026, 12, 3, 15, 0)
      run(socialPool.touchSpeaker(1001L, "喵君", now))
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
      run(
        svc.observeBatch(
          chat,
          List(IncomingLine(1L, 1001L, "喵君", "介绍下我大学同学阿明，外号大猫，超会修电脑", 1000L)),
        ),
      )
      run(socialPool.listPending(chat)).map(_.name) shouldBe List("阿明")

      // 认领前：群友问起「大猫」，座位图已经能提示
      val askEvent = groupMsg(2L, "大猫平时干嘛的", 1001L, chat.chatId)
      val seatBeforeClaim = run(svc.buildSeatMap(chat, askEvent, Nil, "大猫平时干嘛的")).get
      seatBeforeClaim should include("刚听群友提过但还没认出本人")
      seatBeforeClaim should include("阿明（超会修电脑；与喵君：大学同学）")

      // 之后 4004 现身并自报家门「我是大猫」→ 自动认领进正式档案 + 关系边
      val newcomerEvent = groupMsg(3L, "大家好我是大猫", 4004L, chat.chatId)
      run(svc.touchIncoming(newcomerEvent))

      run(socialPool.listPending(chat)) shouldBe empty
      run(socialPool.listActiveFactsFor(4004L, chat)).map(_.content) shouldBe List("超会修电脑")
      run(socialPool.listRelationsFor(4004L, chat)).map(_.relation) shouldBe List("大学同学")
    }
  }
}
