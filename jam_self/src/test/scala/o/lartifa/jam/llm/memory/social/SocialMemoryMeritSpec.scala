package o.lartifa.jam.llm.memory.social

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.database.{ChatTopicCardRecord, SocialProfileFactRecord, SocialProfileRecord}
import o.lartifa.jam.llm.memory.topic_card.TopicCardSettings
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.{ChatTopicCardPool, SocialMemoryPool}
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.SqlDialect
import zio.blocks.sql.zio.TransactorZIO

import java.time.LocalDateTime
import java.util.UUID

class SocialMemoryMeritSpec extends AnyFlatSpec with Matchers {

  private def withPools[A](body: (SocialMemoryPool, ChatTopicCardPool) => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-merit-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    cfg.setDriverClassName("org.h2.Driver")
    cfg.setMaximumPoolSize(2)
    val ds = new HikariDataSource(cfg)
    try {
      val conn = ds.getConnection
      try {
        val st = conn.createStatement()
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
            |  source_chat VARCHAR(64) DEFAULT '' NOT NULL,
            |  memory_tier VARCHAR(16) DEFAULT 'hot' NOT NULL,
            |  confirm_count INT DEFAULT 1 NOT NULL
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
        st.execute(
          """CREATE TABLE chat_topic_cards (
            |  id BIGSERIAL PRIMARY KEY,
            |  chat_type VARCHAR(16) NOT NULL,
            |  chat_id BIGINT NOT NULL,
            |  title VARCHAR(120) NOT NULL,
            |  summary TEXT DEFAULT '' NOT NULL,
            |  participants TEXT DEFAULT '' NOT NULL,
            |  message_count INT DEFAULT 0 NOT NULL,
            |  first_msg_id BIGINT DEFAULT 0 NOT NULL,
            |  last_msg_id BIGINT DEFAULT 0 NOT NULL,
            |  started_at TIMESTAMP NOT NULL,
            |  last_active_at TIMESTAMP NOT NULL,
            |  updated_at TIMESTAMP NOT NULL
            |)""".stripMargin,
        )
        st.close()
      } finally conn.close()
      val xa = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      body(new SocialMemoryPool(xa), new ChatTopicCardPool(xa))
    } finally ds.close()
  }

  private def groupMsg(sender: Long, text: String, groupId: Long = 100L): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = 1L,
      senderId = sender,
      selfId = 999L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = groupId,
      sender = SenderInfo(sender, nickname = Some(s"用户$sender")),
      outbound = null.asInstanceOf[OutboundGateway],
    )

  "SocialKinds & SocialReflector" should "parse and preserve merit facts globally and in consolidation" in {
    SocialKinds.normalizeKind("亮点") shouldBe SocialKinds.Merit
    SocialKinds.normalizeKind("merit") shouldBe SocialKinds.Merit

    val raw =
      """{"profiles":[{"qq_id":377511800,"facts":[{"kind":"merit","content":"独立设计过不拟人的宠物工具 bastet"}]}],"relations":[]}"""
    val delta = SocialReflector.parseDelta(raw, SocialSettings(), allowedQQIds = Set(377511800L)).get
    delta.profiles.head.facts.head.kind shouldBe SocialKinds.Merit

    val guarded = SocialScopeGuard.enforce(delta, ChatInfo("group", 100L), presentSpeakers = Set(377511800L))
    guarded.profiles.head.facts.head.scope shouldBe SocialKinds.ScopeGlobal

    val now = LocalDateTime.of(2026, 12, 13, 21, 0)
    val before = (1L to 4L).map { i =>
      SocialProfileFactRecord(
        id = i,
        qqId = 377511800L,
        kind = if (i == 1) SocialKinds.Merit else SocialKinds.Preference,
        content = if (i == 1) "独立做过宠物工具 bastet" else s"日常偏好较长条目$i",
        source = SocialKinds.SourceAuto,
        status = SocialKinds.StatusActive,
        suppressUntil = None,
        lastConfirmedAt = now,
        updatedAt = now,
      )
    }.toList
    val merged = SocialFactConsolidator.parseAndValidateGlobal(
      377511800L,
      """{"facts":[{"kind":"merit","content":"独立做过宠物工具 bastet"},{"kind":"preference","content":"日常偏好合并一条"}]}""",
      before,
      Nil,
    )
    merged.map(_.map(_.kind)) shouldBe Some(List(SocialKinds.Merit, SocialKinds.Preference))
  }

  "SocialMemoryService.buildSeatMap" should "keep merits silent in normal chat and surface cold/hot merits on praise request" in withPools {
    (pool, topicPool) =>
      val now = LocalDateTime.of(2026, 12, 13, 21, 0)
      val settings = SocialSettings(meritIdleDays = 60, reheatConfirmThreshold = 2)
      val cfg = LLMChatConfig(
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
        topicCard = TopicCardSettings(social = settings),
      )
      val chatClient = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int] = None,
          webSearch: Boolean = false,
          images: List[String] = Nil,
          imageDetail: String = "low",
          reflect: Boolean = false,
          deepThink: Boolean = false,
        ): _root_.zio.Task[String] = _root_.zio.ZIO.succeed("")
      }
      val epochMs = now.atZone(java.time.ZoneId.systemDefault()).toInstant.toEpochMilli
      val service = new SocialMemoryService(
        pool = pool,
        topicPool = topicPool,
        chatClient = chatClient,
        cfg = () => cfg,
        nowMs = () => epochMs,
        botSelfId = () => 999L,
        botName = () => "艾尔菲斯",
      )
      val chat = ChatInfo("group", 100L)

      TestSupport.runZio(pool.touchSpeaker(1211402231L, "喵君", now))
      TestSupport.runZio(pool.touchSpeaker(377511800L, "笨蛋⑨", now))
      TestSupport.runZio(
        pool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 377511800L,
                addAliases = List("⑨姐"),
                affinityDelta = 10,
                facts = List(
                  SocialFactDraft(377511800L, SocialKinds.Impression, "最近聊AI很多", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize),
                ),
              ),
            ),
          ),
          settings,
          now,
        ),
      )
      // 写入一条冷层 merit（模拟 65 天前降冷后仍可被夸人唤醒）
      TestSupport.runZio(
        pool.insertFactWithTier(
          qqId = 377511800L,
          kind = SocialKinds.Merit,
          content = "独立做过不拟人的宠物工具 bastet",
          scope = SocialKinds.ScopeGlobal,
          sourceChat = "",
          memoryTier = SocialKinds.TierCold,
          confirmCount = 1,
          now = now.minusDays(65),
        ),
      )

      // 1) 普通闲聊：merit 静默不占正文，用 DefaultHeader
      val normalSeat = TestSupport.runZio(
        service.buildSeatMap(chat, groupMsg(1211402231L, "晚上吃什么"), Nil, "晚上吃什么"),
      )
      normalSeat.headerOverride shouldBe None
      normalSeat.body.getOrElse("") should not include "bastet"

      // 2) 点名夸人：亮出 ⑨姐 的 merit（包含冷层），使用 PraiseHeader
      val praiseSeat = TestSupport.runZio(
        service.buildSeatMap(
          chat,
          groupMsg(1211402231L, "艾尔菲斯，夸 [CQ:at,qq=377511800] 一句"),
          Nil,
          "艾尔菲斯，夸 [CQ:at,qq=377511800] 一句",
        ),
      )
      praiseSeat.headerOverride shouldBe Some(SocialPromptFormatter.PraiseHeader)
      val praiseBody = praiseSeat.body.getOrElse("")
      praiseBody should include("亮点/长处：独立做过不拟人的宠物工具 bastet")

      // 等待异步冷档案强化写入后，该 merit 应升回 hot（confirmCount=2 >= threshold=2）
      Thread.sleep(150)
      val reloaded = TestSupport.runZio(pool.listActiveFactsFor(377511800L, chat))
      val meritRow = reloaded.find(_.kind == SocialKinds.Merit).get
      meritRow.memoryTier shouldBe SocialKinds.TierHot
      meritRow.confirmCount shouldBe 2
  }

  "SocialMemoryColdOps" should "demote idle merit to cold without deleting and prioritize merit over impressions in bucket cap" in withPools {
    (pool, _) =>
      val now = LocalDateTime.of(2026, 12, 13, 21, 0)
      val settings = SocialSettings(meritIdleDays = 60, maxFactsPerBucket = 2)
      TestSupport.runZio(pool.touchSpeaker(2001L, "神父", now))
      TestSupport.runZio(
        pool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 2001L,
                facts = List(
                  SocialFactDraft(2001L, SocialKinds.Merit, "写故事节奏稳且会埋伏笔", scope = SocialKinds.ScopeGlobal),
                ),
              ),
            ),
          ),
          settings,
          now.minusDays(65),
        ),
      )
      val changed = TestSupport.runZio(pool.retireStaleAutoFacts(settings, now))
      changed shouldBe 1
      val factsAfterIdle = TestSupport.runZio(pool.listActiveFactsFor(2001L))
      factsAfterIdle should have size 1
      factsAfterIdle.head.memoryTier shouldBe SocialKinds.TierCold

      // 同桶超限降冷：address 与 merit 应优先留在 hot，impression 先降冷
      val chat = ChatInfo("group", 88L)
      TestSupport.runZio(
        pool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 2001L,
                facts = List(
                  SocialFactDraft(2001L, SocialKinds.Merit, "热心帮群友调代码", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize, privateToChat = true),
                  SocialFactDraft(2001L, SocialKinds.Impression, "普通水群印象一", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize),
                  SocialFactDraft(2001L, SocialKinds.Impression, "普通水群印象二", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize),
                ),
              ),
            ),
          ),
          settings,
          now,
        ),
      )
      val demoted = TestSupport.runZio(pool.trimFactsOverBucketCap(2001L, maxPerBucket = 2))
      demoted shouldBe 1
      val afterTrim = TestSupport.runZio(pool.listActiveFactsFor(2001L, chat))
      val hotContents = afterTrim.filter(f => SocialKinds.isHot(f.memoryTier)).map(_.content)
      hotContents should contain("热心帮群友调代码")
  }
}
