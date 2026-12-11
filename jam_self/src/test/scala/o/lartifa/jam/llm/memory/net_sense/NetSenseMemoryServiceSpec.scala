package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.testing.TestSupport

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardSettings}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, NetSensePool}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Runtime, Task, Unsafe, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import zio.blocks.sql.*

class NetSenseMemoryServiceSpec extends AnyFlatSpec with Matchers {



  private val fixedNowMs = 1_733_328_000_000L
  private val fixedNow: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(fixedNowMs), ZoneId.systemDefault())

  private def baseCfg(
    netSense: NetSenseSettings,
    reflectApiKey: String = "",
  ): LLMChatConfig =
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
      topicCard = TopicCardSettings(netSense = netSense),
      reflectApiKey = reflectApiKey,
    )

  private def msgRecord(
    id: Long,
    senderId: Long,
    name: String,
    text: String,
    ts: LocalDateTime,
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = id,
      messageType = "group",
      postType = "message",
      rawMessage = text,
      selfId = 100L,
      senderId = senderId,
      groupId = 99L,
      senderName = name,
      timestamp = ts,
    )

  private def withService[A](
    recentMsgs: AtomicReference[Seq[MessageRecord]] = new AtomicReference(Nil),
    cards: AtomicReference[Seq[ChatTopicCardRecord]] = new AtomicReference(Nil),
    reflectReply: AtomicReference[String] = new AtomicReference("[]"),
    reflectUserCalls: AtomicReference[List[String]] = new AtomicReference(Nil),
    reflectKey: String = "",
    chats: List[ChatInfo] = Nil,
    preferredNames: Map[Long, String] = Map.empty,
    quotedById: Map[Long, MessageRecord] = Map.empty,
  )(body: (NetSensePool, NetSenseMemoryService, AtomicReference[LLMChatConfig]) => A): A = {
    Class.forName("org.h2.Driver")
    val hikari = new HikariConfig()
    hikari.setJdbcUrl(
      s"jdbc:h2:mem:jam-netsense-svc-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    hikari.setDriverClassName("org.h2.Driver")
    hikari.setMaximumPoolSize(2)
    val ds = new HikariDataSource(hikari)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
        st.execute(
          """CREATE TABLE net_sense_terms (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR DEFAULT '' NOT NULL,
            |  chat_id BIGINT DEFAULT -1 NOT NULL,
            |  term VARCHAR(80) DEFAULT '' NOT NULL,
            |  aliases TEXT DEFAULT '' NOT NULL,
            |  meaning TEXT DEFAULT '' NOT NULL,
            |  usage_hint TEXT DEFAULT '' NOT NULL,
            |  related_terms TEXT DEFAULT '' NOT NULL,
            |  source VARCHAR(32) DEFAULT 'manual' NOT NULL,
            |  confidence INT DEFAULT 3 NOT NULL,
            |  hit_count INT DEFAULT 0 NOT NULL,
            |  suppress_until TIMESTAMP,
            |  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      val pool = new NetSensePool(xa)
      val cfgRef = new AtomicReference(
        baseCfg(
          NetSenseSettings(enabled = true, taughtConfidence = 3, maxPromptTerms = 4, maxPromptChars = 360),
          reflectApiKey = reflectKey,
        ),
      )
      val fakeClient = new OpenAiChatClient(() => cfgRef.get()) {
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
          ZIO.succeed {
            reflectUserCalls.updateAndGet(_ :+ user)
            reflectReply.get()
          }
      }
      val fakeTopicPool = new ChatTopicCardPool(null) {
        override def listLatest(chat: ChatInfo, limit: Int): Task[Seq[ChatTopicCardRecord]] =
          ZIO.succeed(cards.get().take(limit))
      }
      val svc = new NetSenseMemoryService(
        pool = pool,
        topicPool = fakeTopicPool,
        chatClient = fakeClient,
        cfg = () => cfgRef.get(),
        nowMs = () => fixedNowMs,
        recentMessages = (_, _) => ZIO.succeed(recentMsgs.get()),
        activeChats = () => chats,
        preferredNamesLookup = _ => ZIO.succeed(preferredNames),
        lookupMessageById = id => ZIO.succeed(quotedById.get(id)),
        characterName = () => "艾尔菲斯",
      )
      body(pool, svc, cfgRef)
    } finally ds.close()
  }

  "NetSenseMemoryService" should "fast-lane teach and inject matched terms" in withService() {
    (pool, svc, _) =>
      val chat = ChatInfo(MessageType.GROUP, 99L)
      TestSupport.runZio(
        svc.observeFastTurn(
          chat,
          IncomingLine(1L, 2L, "甲", "绝绝子就是特别好", fixedNowMs),
        ),
      )
      val row = TestSupport.runZio(pool.findByTerm(chat, "绝绝子")).get
      row.meaning shouldBe "特别好"
      row.source shouldBe NetSenseSources.TaughtByUser
      row.confidence shouldBe 3

      val bits = TestSupport.runZio(svc.buildPromptBits(chat, Seq("刚才聊梗"), "今天绝绝子"))
      bits.get should include("绝绝子：特别好")
  }

  it should "extract long meme explanations via reflect fast-lane with neighbor lines and match via related terms" in {
    val neighbor = msgRecord(10L, 42L, "喵君", "九姐姐打字又出事了", fixedNow.minusSeconds(20))
    val otherSpeaker = msgRecord(11L, 77L, "路人", "哈哈", fixedNow.minusSeconds(10))
    val recentRef = new AtomicReference[Seq[MessageRecord]](Seq(otherSpeaker, neighbor))
    val callsRef = new AtomicReference[List[String]](Nil)
    val replyRef = new AtomicReference[String](
      """[{"term":"极速暗器","meaning":"九姐姐用 mac 打计算器 jisuanqi 拆成 ji su an qi 打出的错字梗","aliases":[],"usage_hint":"笔误时用，例如：在内部火影通道使用极速暗器","related_terms":["内部火影通道","jisuanqi"]}]""",
    )
    withService(
      recentMsgs = recentRef,
      reflectReply = replyRef,
      reflectUserCalls = callsRef,
      reflectKey = "sk-reflect",
    ) { (pool, svc, _) =>
      val chat = ChatInfo(MessageType.GROUP, 99L)
      val text =
        "@艾尔菲斯 极速暗器，这个梗是九姐姐用离谱的 mac 打计算器（jisuanqi），结果被奇怪的拆分成了 ji su an qi，这个梗经常跟内部火影通道连着用，在笔误的时候可以提到"
      TestSupport.runZio(svc.observeFastTurn(chat, IncomingLine(12L, 42L, "喵君", text, fixedNowMs)))

      callsRef.get() should have size 1
      callsRef.get().head should include("九姐姐打字又出事了")
      callsRef.get().head should not include "哈哈"

      val saved = TestSupport.runZio(pool.findByTerm(chat, "极速暗器")).get
      saved.meaning should include("ji su an qi")
      saved.usageHint should include("内部火影通道")
      saved.source shouldBe NetSenseSources.TaughtByUser

      val relatedHit = TestSupport.runZio(svc.buildPromptBits(chat, Nil, "刚才走内部火影通道了"))
      relatedHit.get should include("极速暗器")
      relatedHit.get should include("用法：笔误时用")
    }
  }

  it should "not write anything when fast-lane reflect returns empty array" in {
    val replyRef = new AtomicReference[String]("[]")
    val callsRef = new AtomicReference[List[String]](Nil)
    withService(
      reflectReply = replyRef,
      reflectUserCalls = callsRef,
      reflectKey = "sk-reflect",
    ) { (pool, svc, _) =>
      val chat = ChatInfo(MessageType.GROUP, 99L)
      TestSupport.runZio(
        svc.observeFastTurn(
          chat,
          IncomingLine(20L, 42L, "喵君", "请问一下极速暗器这个梗是什么意思呀", fixedNowMs),
        ),
      )
      callsRef.get() should have size 1
      TestSupport.runZio(pool.listScopedOnly(chat, now = fixedNow)) shouldBe empty
    }
  }

  it should "extract from raw message_records during nightly maintenance instead of truncated card summaries" in {
    val card = ChatTopicCardRecord(
      id = 1L,
      chatType = "group",
      chatId = 99L,
      title = "聊天错字",
      summary = "大家聊起打字手滑的事情",
      participants = "喵君, 花匠",
      messageCount = 4,
      startedAt = fixedNow.minusHours(2),
      lastActiveAt = fixedNow.minusHours(1),
      updatedAt = fixedNow.minusHours(1),
    )
    val rawMsgs = Seq(
      msgRecord(2L, 42L, "喵君", "其实就是计算器 jisuanqi 拆成 ji su an qi 才叫极速暗器的", fixedNow.minusMinutes(90)),
      msgRecord(1L, 7L, "花匠", "原来如此！", fixedNow.minusMinutes(89)),
    )
    val callsRef = new AtomicReference[List[String]](Nil)
    val replyRef = new AtomicReference[String](
      """[{"term":"极速暗器","meaning":"计算器拼音 jisuanqi 错拆成 ji su an qi 的错字梗","aliases":[],"usage_hint":"打错字时调侃","related_terms":["jisuanqi"]}]""",
    )
    val chat = ChatInfo(MessageType.GROUP, 99L)
    withService(
      recentMsgs = new AtomicReference(rawMsgs),
      cards = new AtomicReference(Seq(card)),
      reflectReply = replyRef,
      reflectUserCalls = callsRef,
      reflectKey = "sk-reflect",
      chats = List(chat),
    ) { (pool, svc, _) =>
      TestSupport.runZio(svc.runNightlyMaintenance())

      callsRef.get().exists(_.contains("ji su an qi")) shouldBe true
      val row = TestSupport.runZio(pool.findByTerm(chat, "极速暗器")).get
      row.source shouldBe NetSenseSources.NightlyExtract
      row.confidence shouldBe 2
      row.meaning should include("ji su an qi")
    }
  }

  it should "skip work when disabled" in withService() { (pool, svc, cfgRef) =>
    cfgRef.set(baseCfg(NetSenseSettings(enabled = false)))
    val chat = ChatInfo(MessageType.GROUP, 11L)
    TestSupport.runZio(
      svc.observeFastTurn(
        chat,
        IncomingLine(1L, 2L, "甲", "绝绝子就是特别好", 1L),
      ),
    )
    TestSupport.runZio(pool.findByTerm(chat, "绝绝子")) shouldBe None
    TestSupport.runZio(svc.buildPromptBits(chat, Nil, "绝绝子")) shouldBe None
  }

  it should "only scan the short noon window when running noon maintenance" in {
    val recent = Seq(
      msgRecord(3L, 42L, "喵君", "窗外近窗梗：极速暗器", fixedNow.minusHours(2)),
      msgRecord(2L, 7L, "花匠", "远窗外旧梗：不该出现", fixedNow.minusHours(10)),
    )
    val callsRef = new AtomicReference[List[String]](Nil)
    val replyRef = new AtomicReference[String](
      """[{"term":"极速暗器","meaning":"近窗提炼","aliases":[],"usage_hint":"","related_terms":[]}]""",
    )
    val chat = ChatInfo(MessageType.GROUP, 99L)
    withService(
      recentMsgs = new AtomicReference(recent),
      reflectReply = replyRef,
      reflectUserCalls = callsRef,
      reflectKey = "sk-reflect",
      chats = List(chat),
    ) { (pool, svc, _) =>
      TestSupport.runZio(svc.runNoonMaintenance(windowHours = 6))
      val prompt = callsRef.get().mkString("\n")
      prompt should include("极速暗器")
      prompt should not include "不该出现"
      val row = TestSupport.runZio(pool.findByTerm(chat, "极速暗器")).get
      row.meaning should include("近窗")
    }
  }

  it should "resolve preferred names and expand quotes and mentions when extracting from conversation" in {
    val botPrev = msgRecord(1L, 100L, "艾尔菲斯", "今天谁值班", fixedNow.minusMinutes(20))
    val recent = Seq(
      msgRecord(2L, 42L, "Sinar", "[CQ:reply,id=1]呼叫[CQ:at,qq=7]极速暗器上线了", fixedNow.minusMinutes(10)),
    )
    val callsRef = new AtomicReference[List[String]](Nil)
    val chat = ChatInfo(MessageType.GROUP, 99L)
    withService(
      recentMsgs = new AtomicReference(recent),
      reflectReply = new AtomicReference("[]"),
      reflectUserCalls = callsRef,
      reflectKey = "sk-reflect",
      chats = List(chat),
      preferredNames = Map(42L -> "喵君", 7L -> "花匠"),
      quotedById = Map(1L -> botPrev),
    ) { (_, svc, _) =>
      TestSupport.runZio(svc.runNightlyMaintenance())
      val prompt = callsRef.get().mkString("\n")
      prompt should include("喵君：[引用]你：今天谁值班呼叫 @花匠极速暗器上线了")
      prompt should not include "Sinar"
    }
  }
}
