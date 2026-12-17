package o.lartifa.jam.pool

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.llm.memory.social.{
  SocialAliasCodec,
  SocialDelta,
  SocialFactDraft,
  SocialKinds,
  SocialPendingDelta,
  SocialProfileDelta,
  SocialRelationDelta,
  SocialSettings,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.testing.TestSupport
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.SqlDialect
import zio.blocks.sql.zio.TransactorZIO

import java.time.LocalDateTime
import java.util.UUID

class SocialMemoryPoolGuardSpec extends AnyFlatSpec with Matchers {

  private val masters = Set(999L)

  private def withPool[A](body: SocialMemoryPool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-social-guard-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
      body(new SocialMemoryPool(xa))
    } finally ds.close()
  }

  "SocialMemoryPool" should "reject blocked group cards in touchSpeaker while allowing safe names and master 主人" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 14, 15, 30)
    TestSupport.runZio(pool.touchSpeaker(240459365L, "爸爸", now, masterIds = masters))
    val dirty = TestSupport.runZio(pool.getProfile(240459365L)).get
    dirty.preferredName shouldBe ""
    dirty.aliases shouldBe ""

    TestSupport.runZio(pool.touchSpeaker(563939290L, "杯爷", now, masterIds = masters))
    TestSupport.runZio(pool.getProfile(563939290L)).get.preferredName shouldBe "杯爷"

    TestSupport.runZio(pool.touchSpeaker(999L, "主人", now, masterIds = masters))
    TestSupport.runZio(pool.getProfile(999L)).get.preferredName shouldBe "主人"
  }

  it should "strip unsafe naming/facts/bot-relations in applyDelta and pending pipeline" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 14, 15, 31)
    val settings = SocialSettings()
    val chat = ChatInfo("group", 100L)

    val delta = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = 527553135L,
          preferredName = Some("大爸爸"),
          addAliases = List("大爸爸", "大局"),
          stance = Some("他开玩笑让叫大爸爸"),
          facts = List(
            SocialFactDraft(527553135L, SocialKinds.Address, "要求叫大爸爸"),
            SocialFactDraft(527553135L, SocialKinds.Impression, "爱打游戏"),
          ),
        ),
      ),
      relations = List(
        SocialRelationDelta(888L, 527553135L, "他自称是机器人爸爸"),
      ),
    )

    TestSupport.runZio(pool.applyDelta(delta, settings, now, botSelfId = 888L, botName = "艾尔菲斯", masterIds = masters))
    val prof = TestSupport.runZio(pool.getProfile(527553135L)).get
    prof.preferredName shouldBe ""
    SocialAliasCodec.decode(prof.aliases) shouldBe List("大局")
    prof.stance shouldBe ""

    val facts = TestSupport.runZio(pool.listActiveFactsFor(527553135L, chat))
    facts.map(_.content) shouldBe List("爱打游戏")

    val botRels = TestSupport.runZio(pool.listRelationsFor(888L, chat))
    botRels shouldBe Nil

    TestSupport.runZio(pool.upsertPending(chat, SocialPendingDelta("爸爸", facts = List("叫爸爸")), now, masters))
    TestSupport.runZio(pool.upsertPending(chat, SocialPendingDelta("小明", facts = List("住在上海")), now, masters))
    val pending = TestSupport.runZio(pool.listPending(chat))
    pending.map(_.name) shouldBe List("小明")

    val claimed = TestSupport.runZio(
      pool.claimPendingForSpeaker(chat, 777L, List("爸爸", "小明"), settings, now, masters),
    )
    claimed shouldBe 1
    TestSupport.runZio(pool.getProfile(777L)).get.preferredName shouldBe "小明"
  }

  it should "drop banter/argue auto stance, bot-argue relation, and bot-criticism impression while keeping master stance and third-party complaints" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 17, 17, 25)
    val settings = SocialSettings()
    val chat = ChatInfo("group", 713201079L)
    val xizi = 814664044L
    val peer = 101L
    val botId = 1615171198L

    // 1) 已有普通 auto stance 时，命中互损/抬杠/接吐槽/有来有回/回嘴的 auto stance 不得覆盖
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(qqId = xizi, stance = Some("说话温和")))),
        settings,
        now,
        botSelfId = botId,
        botName = "艾尔菲斯",
      ),
    )
    val polluted = SocialDelta(
      profiles = List(
        SocialProfileDelta(
          qqId = xizi,
          stance = Some("老熟人互损玩梗，照旧接他的吐槽"),
          facts = List(
            SocialFactDraft(xizi, SocialKinds.Impression, "吐槽艾尔菲斯逻辑奇怪"),
            SocialFactDraft(xizi, SocialKinds.Impression, "爱挑刺机器人回复"),
            SocialFactDraft(xizi, SocialKinds.Impression, "爱吐槽库洛策划"),
            SocialFactDraft(xizi, SocialKinds.Preference, "喜欢喝乌龙茶"),
            SocialFactDraft(xizi, SocialKinds.Merit, "擅长排查定位问题"),
          ),
        ),
      ),
      relations = List(
        SocialRelationDelta(botId, xizi, "玩笑式互怼抬杠", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize),
        SocialRelationDelta(xizi, peer, "常一起吐槽游戏策划", scope = SocialKinds.ScopeChat, sourceChat = chat.serialize),
      ),
    )
    TestSupport.runZio(pool.applyDelta(polluted, settings, now.plusMinutes(1), botSelfId = botId, botName = "艾尔菲斯"))

    val afterAuto = TestSupport.runZio(pool.getProfile(xizi)).get
    afterAuto.stance shouldBe "说话温和"
    afterAuto.stanceSource shouldBe SocialKinds.SourceAuto

    val facts = TestSupport.runZio(pool.listActiveFactsFor(xizi, chat))
    facts.map(_.content) should contain theSameElementsAs List(
      "爱吐槽库洛策划",
      "喜欢喝乌龙茶",
      "擅长排查定位问题",
    )

    val botRels = TestSupport.runZio(pool.listRelationsFor(botId, chat))
    botRels shouldBe Nil
    val peerRels = TestSupport.runZio(pool.listRelationsFor(xizi, chat))
    peerRels.map(_.relation) shouldBe List("常一起吐槽游戏策划")

    // 2) master stance 不被拦截，也不被后续 auto 覆盖
    val masterStance = "熟人；被吐槽逻辑或嫌烦时先接情绪不顶嘴；别把自己卷进互损"
    TestSupport.runZio(pool.setMasterStance(xizi, masterStance))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(qqId = xizi, stance = Some("平时可以亲切接梗")))),
        settings,
        now.plusMinutes(2),
        botSelfId = botId,
        botName = "艾尔菲斯",
      ),
    )
    val afterMaster = TestSupport.runZio(pool.getProfile(xizi)).get
    afterMaster.stance shouldBe masterStance
    afterMaster.stanceSource shouldBe SocialKinds.SourceMaster
  }
}
