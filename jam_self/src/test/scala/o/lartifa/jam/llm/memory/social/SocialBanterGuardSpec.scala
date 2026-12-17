package o.lartifa.jam.llm.memory.social

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.database.SocialProfileRecord
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.llm.memory.preference.PreferenceSettings
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardSettings}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, SocialMemoryPool}
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.SqlDialect
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class SocialBanterGuardSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 17, 17, 20)

  "SocialBanterGuard" should "block banter/argue auto stances while preserving normal and master stances" in {
    val blocked = List(
      "老熟人互损玩梗，照旧接他的吐槽",
      "常互损",
      "爱互怼",
      "喜欢抬杠",
      "拌嘴搭子",
      "爱斗嘴",
      "有来有回",
      "被吐槽时回嘴",
      "接吐槽",
      "接他吐槽",
      "顶嘴",
    )
    blocked.foreach { s =>
      withClue(s"expected blocked auto stance: [$s]") {
        SocialBanterGuard.isBlockedAutoStance(s) shouldBe true
      }
      SocialBanterGuard.sanitizeAutoStance(Some(s)) shouldBe None
    }

    val allowed = List(
      "平时可以亲切接梗",
      "熟人，聊游戏可陪着吐槽",
      "说话随便，爱开玩笑",
      "熟人；被吐槽逻辑时先接情绪不顶嘴",
    )
    allowed.foreach { s =>
      withClue(s"expected allowed auto stance: [$s]") {
        SocialBanterGuard.isBlockedAutoStance(s) shouldBe false
      }
      SocialBanterGuard.sanitizeAutoStance(Some(s)) shouldBe Some(s)
    }
  }

  it should "block bot-criticism auto impressions while allowing third-party complaints, preferences, and merits" in {
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "经常吐槽机器人逻辑", SocialKinds.SourceAuto) shouldBe true
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "爱挑刺bot回复", SocialKinds.SourceAuto) shouldBe true
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "觉得艾尔菲斯功能没用", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe true
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "拿艾尔菲斯记忆状态来吐槽", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe true
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "吐槽她的逻辑太差", SocialKinds.SourceAuto) shouldBe true

    // master 录入不受限
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "经常吐槽机器人逻辑", SocialKinds.SourceMaster) shouldBe false

    // 第三人/游戏/工作吐槽、中性偏好、夸机器人、merit 均放行
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "爱吐槽库洛策划", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe false
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "经常吐槽工作加班", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe false
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Preference, "喜欢猫", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe false
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Impression, "夸机器人记性好", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe false
    SocialBanterGuard.isBotCriticismFact(SocialKinds.Merit, "帮大家修好机器人脚本", SocialKinds.SourceAuto, "艾尔菲斯") shouldBe false
  }

  it should "block bot-argue relations in SocialScopeGuard while keeping third-party and master relations" in {
    val chat = ChatInfo("group", 713201079L)
    val botId = 1615171198L
    val xizi = 814664044L
    val peer = 101L
    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = xizi,
          stance = Some("老熟人互损，照旧接他的吐槽"),
          facts = List(
            SocialFactDraft(xizi, SocialKinds.Impression, "吐槽艾尔菲斯夸的点好奇怪"),
            SocialFactDraft(xizi, SocialKinds.Impression, "经常吐槽游戏策划"),
          ),
        ),
      ),
      relations = List(
        SocialRelationDelta(botId, xizi, "玩笑式互怼抬杠"),
        SocialRelationDelta(botId, peer, "常一起吐槽游戏策划"),
        SocialRelationDelta(xizi, peer, "爱互损的好友"),
      ),
    )

    val guarded = SocialScopeGuard.enforce(
      delta,
      chat,
      presentSpeakers = Set(xizi, peer),
      botSelfId = botId,
      botName = "艾尔菲斯",
    )
    guarded.profiles.head.stance shouldBe None
    guarded.profiles.head.facts.map(_.content) shouldBe List("经常吐槽游戏策划")
    guarded.relations.map(_.relation) shouldBe List("常一起吐槽游戏策划", "爱互损的好友")
  }

  it should "preserve master stance containing banter words in SocialPromptFormatter while sanitizing auto stance" in {
    val autoDirty = SocialProfileRecord(
      qqId = 101L,
      preferredName = "甲",
      stance = "老熟人互损",
      stanceSource = SocialKinds.SourceAuto,
      lastSeenAt = now,
      updatedAt = now,
    )
    val masterExplicit = SocialProfileRecord(
      qqId = 102L,
      preferredName = "乙",
      stance = "老熟人，可以互损",
      stanceSource = SocialKinds.SourceMaster,
      lastSeenAt = now,
      updatedAt = now,
    )
    val autoLine = SocialPromptFormatter.formatPerson(101L, autoDirty, Nil)
    val masterLine = SocialPromptFormatter.formatPerson(102L, masterExplicit, Nil)
    autoLine should not include "互损"
    masterLine should include("老熟人，可以互损")
  }

  "SocialMemoryService.observeBatch" should "prevent joking-wrapper bot-logic complaints from writing banter stance, bot relation, or bot-criticism impression" in {
    Class.forName("org.h2.Driver")
    val hikari = new HikariConfig()
    hikari.setJdbcUrl(
      s"jdbc:h2:mem:jam-banter-svc-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
    )
    hikari.setDriverClassName("org.h2.Driver")
    hikari.setMaximumPoolSize(2)
    val ds = new HikariDataSource(hikari)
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
            |  memory_tier VARCHAR(16) DEFAULT 'hot' NOT NULL, confirm_count INT DEFAULT 1 NOT NULL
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
      val pool = new SocialMemoryPool(xa)
      val topicPool = new ChatTopicCardPool(xa)
      val cfg = LLMChatConfig(
        enabled = true,
        baseUrl = "http://localhost",
        apiKey = "sk-test",
        model = "m",
        persona = "艾尔菲斯",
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
        topicCard = TopicCardSettings(
          social = SocialSettings(enabled = true),
          preference = PreferenceSettings(enabled = false),
        ),
        reflectApiKey = "sk-reflect",
      )

      val botId = 1615171198L
      val xizi = 814664044L
      val peer = 101L
      val chat = ChatInfo("group", 713201079L)
      val captured = new CopyOnWriteArrayList[(String, String)]()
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
          captured.add((system, user))
          ZIO.succeed(
            s"""{
               |  "profiles":[
               |    {
               |      "qq_id": $xizi,
               |      "stance": "老熟人互损玩梗，照旧接他的吐槽",
               |      "facts":[
               |        {"kind":"impression","content":"经常吐槽艾尔菲斯夸的点好奇怪","private_to_chat":true},
               |        {"kind":"impression","content":"拿机器人记忆状态来吐槽","private_to_chat":true},
               |        {"kind":"impression","content":"常吐槽库洛策划太抠门","private_to_chat":true},
               |        {"kind":"preference","content":"爱喝冰美式"},
               |        {"kind":"merit","content":"帮群友写过脚本"}
               |      ]
               |    }
               |  ],
               |  "relations":[
               |    {"user_a":$botId,"user_b":$xizi,"relation":"玩笑式互怼抬杠"},
               |    {"user_a":$xizi,"user_b":$peer,"relation":"常一起吐槽库洛策划"}
               |  ]
               |}""".stripMargin,
          )
        }
      }

      TestSupport.runZio(pool.touchSpeaker(xizi, "习子", now, botSelfId = botId, botName = "艾尔菲斯"))
      TestSupport.runZio(pool.touchSpeaker(peer, "真葱", now, botSelfId = botId, botName = "艾尔菲斯"))
      TestSupport.runZio(
        pool.applyDelta(
          SocialDelta(profiles = List(SocialProfileDelta(qqId = xizi, stance = Some("态度温和")))),
          cfg.topicCard.social,
          now,
          botSelfId = botId,
          botName = "艾尔菲斯",
        ),
      )

      val svc = new SocialMemoryService(
        pool = pool,
        topicPool = topicPool,
        chatClient = stubClient,
        cfg = () => cfg,
        nowMs = () => 1765963200000L,
        groupMembersLookup = _ => ZIO.succeed(Nil),
        botSelfId = () => botId,
        botName = () => "艾尔菲斯",
        masterIds = () => Set(999L),
      )

      val batch = List(
        IncomingLine(1L, xizi, "习子", "哈哈艾尔菲斯你这逻辑又抽风了，夸的点好奇怪", 1L),
        IncomingLine(2L, peer, "真葱", "库洛这活动策划真离谱", 2L),
      )
      TestSupport.runZio(svc.observeBatch(chat, batch))

      captured.size shouldBe 1
      val (sysPrompt, userPrompt) = captured.get(0)
      sysPrompt should not include "互损还是真凶"
      userPrompt should not include "互损还是真凶"
      sysPrompt should include("区分吐槽对象，不赌语气是否玩笑")

      val prof = TestSupport.runZio(pool.getProfile(xizi)).get
      prof.stance shouldBe "态度温和"

      val facts = TestSupport.runZio(pool.listActiveFactsFor(xizi, chat))
      facts.map(_.content) should contain theSameElementsAs List(
        "常吐槽库洛策划太抠门",
        "爱喝冰美式",
        "帮群友写过脚本",
      )

      TestSupport.runZio(pool.listRelationsFor(botId, chat)) shouldBe Nil
      TestSupport.runZio(pool.listRelationsFor(xizi, chat)).map(_.relation) shouldBe List("常一起吐槽库洛策划")
    } finally ds.close()
  }
}
