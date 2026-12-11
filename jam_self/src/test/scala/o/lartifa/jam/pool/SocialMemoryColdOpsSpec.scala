package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import o.lartifa.jam.llm.memory.social.{
  SocialAliasCodec,
  SocialDelta,
  SocialFactDraft,
  SocialKinds,
  SocialProfileDelta,
  SocialRelationDelta,
  SocialSettings,
}
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO

import java.time.LocalDateTime
import java.util.UUID
import zio.blocks.sql.*

class SocialMemoryColdOpsSpec extends AnyFlatSpec with Matchers {

  private def withPool[A](body: SocialMemoryPool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-social-cold-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;NON_KEYWORDS=VALUE,TYPE",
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
      } finally conn.close()
      val tx = TransactorZIO.fromDataSource(ds, SqlDialect.PostgreSQL)
      body(new SocialMemoryPool(tx))
    } finally ds.close()
  }

  "cold ops" should "重复写入时增加 confirm_count 并升回热层" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 11, 12, 0)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              7001L,
              facts = List(SocialFactDraft(7001L, SocialKinds.Preference, "养了猫 mushroom")),
            ),
          ),
        ),
        settings,
        now.minusDays(30),
      ),
    )
    TestSupport.runZio(pool.retireStaleAutoFacts(settings, now))
    val cold = TestSupport.runZio(pool.listActiveFactsFor(7001L))
    cold should have size 1
    cold.head.memoryTier shouldBe SocialKinds.TierCold
    cold.head.confirmCount shouldBe 0

    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              7001L,
              facts = List(SocialFactDraft(7001L, SocialKinds.Preference, "养了猫 mushroom")),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    val hot = TestSupport.runZio(pool.listActiveFactsFor(7001L))
    hot should have size 1
    hot.head.memoryTier shouldBe SocialKinds.TierHot
    hot.head.confirmCount shouldBe 1
  }

  it should "唤醒冷档案达到阈值后回温" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 11, 12, 0)
    val settings = SocialSettings(reheatConfirmThreshold = 2)
    TestSupport.runZio(
      pool.insertFactWithTier(
        qqId = 7002L,
        kind = SocialKinds.Preference,
        content = "养了13岁孟加拉混血猫 mushroom",
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
        memoryTier = SocialKinds.TierCold,
        confirmCount = 0,
        now = now.minusDays(40),
      ),
    )
    val id = TestSupport.runZio(pool.listActiveFactsFor(7002L)).head.id
    TestSupport.runZio(pool.reinforceColdFacts(List(id), settings, now.minusHours(1)))
    val mid = TestSupport.runZio(pool.listActiveFactsFor(7002L)).head
    mid.memoryTier shouldBe SocialKinds.TierCold
    mid.confirmCount shouldBe 1
    TestSupport.runZio(pool.reinforceColdFacts(List(id), settings, now))
    val after = TestSupport.runZio(pool.listActiveFactsFor(7002L)).head
    after.memoryTier shouldBe SocialKinds.TierHot
    after.confirmCount shouldBe 2
  }

  it should "impression 真删、preference/address 降入 cold，并保护 master" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 5, 2, 0)
    val settings = SocialSettings(
      impressionIdleDays = 7,
      preferenceIdleDays = 21,
      addressIdleDays = 90,
      relationIdleDays = 30,
      strongRelationIdleDays = 90,
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 5001L,
              facts = List(
                SocialFactDraft(5001L, SocialKinds.Impression, "8天前旧评价"),
                SocialFactDraft(5001L, SocialKinds.Preference, "25天前旧喜好"),
                SocialFactDraft(5001L, SocialKinds.Address, "95天前旧称呼"),
              ),
            ),
          ),
          relations = List(
            SocialRelationDelta(5001L, 5002L, "35天前弱关系", scope = SocialKinds.ScopeGlobal),
            SocialRelationDelta(5001L, 5003L, "40天前强关系", scope = SocialKinds.ScopeGlobal),
          ),
        ),
        settings,
        now.minusDays(95),
      ),
    )
    TestSupport.runZio(pool.applyDelta(SocialDelta(relations = List(SocialRelationDelta(5001L, 5003L, "40天前强关系", scope = SocialKinds.ScopeGlobal))), settings, now.minusDays(41)))
    TestSupport.runZio(pool.applyDelta(SocialDelta(relations = List(SocialRelationDelta(5001L, 5003L, "40天前强关系", scope = SocialKinds.ScopeGlobal))), settings, now.minusDays(40)))
    TestSupport.runZio(pool.retireAutoFactsByKeywords(5001L, List("8天前", "25天前")))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(5001L, facts = List(SocialFactDraft(5001L, SocialKinds.Impression, "8天前旧评价"))))),
        settings,
        now.minusDays(8),
      ),
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(5001L, facts = List(SocialFactDraft(5001L, SocialKinds.Preference, "25天前旧喜好"))))),
        settings,
        now.minusDays(25),
      ),
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(5001L, facts = List(SocialFactDraft(5001L, SocialKinds.Impression, "3天前新评价"))))),
        settings,
        now.minusDays(3),
      ),
    )
    TestSupport.runZio(pool.addMasterFact(5001L, "主人录入永不过期", SocialKinds.Impression))
    TestSupport.runZio(pool.retireStaleAutoFacts(settings, now)) shouldBe 3
    val afterRetire = TestSupport.runZio(pool.listActiveFactsFor(5001L))
    afterRetire.map(_.content).toSet shouldBe Set("主人录入永不过期", "3天前新评价", "25天前旧喜好", "95天前旧称呼")
    afterRetire.filter(_.content.contains("旧")).forall(f => SocialKinds.isCold(f.memoryTier)) shouldBe true
    TestSupport.runZio(pool.retireStaleRelations(settings, now)) shouldBe 1
    TestSupport.runZio(pool.listRelationsAmong(List(5001L, 5002L, 5003L), minEvidence = 1)).map(_.relation) shouldBe List("40天前强关系")
  }

  it should "热层超限降入 cold，并可按关键词推翻 auto" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 5, 2, 0)
    val group = ChatInfo("group", 77L)
    val settings = SocialSettings(maxFactsPerBucket = 2, maxAliasesPerPerson = 3)
    TestSupport.runZio(pool.addMasterFact(6001L, "主人手写永不裁"))
    (1 to 4).foreach { i =>
      TestSupport.runZio(
        pool.applyDelta(
          SocialDelta(
            profiles = List(
              SocialProfileDelta(
                qqId = 6001L,
                preferredName = if (i == 1) Some("正主") else None,
                addAliases = List(s"外号$i"),
                facts = List(
                  SocialFactDraft(
                    6001L,
                    SocialKinds.Impression,
                    s"第${i}条状态",
                    scope = SocialKinds.ScopeChat,
                    sourceChat = group.serialize,
                  ),
                ),
              ),
            ),
          ),
          settings,
          now.plusMinutes(i.toLong),
        ),
      )
    }
    SocialAliasCodec.decode(TestSupport.runZio(pool.getProfile(6001L)).get.aliases) shouldBe List("正主", "外号3", "外号4")
    TestSupport.runZio(pool.trimFactsOverBucketCap(6001L, maxPerBucket = 2)) shouldBe 2
    val afterTrim = TestSupport.runZio(pool.listActiveFactsFor(6001L, group))
    afterTrim.count(f => SocialKinds.isHot(f.memoryTier) && f.source == SocialKinds.SourceAuto) shouldBe 2
    afterTrim.count(f => SocialKinds.isCold(f.memoryTier)) shouldBe 2
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 6001L,
              retireFacts = List("第3条", "主人手写"),
              facts = List(
                SocialFactDraft(6001L, SocialKinds.Impression, "替代第3条的新近况", scope = SocialKinds.ScopeChat, sourceChat = group.serialize),
              ),
            ),
          ),
        ),
        settings,
        now.plusMinutes(10),
      ),
    )
    val after = TestSupport.runZio(pool.listActiveFactsFor(6001L, group)).map(_.content)
    after should contain("主人手写永不裁")
    after should contain("替代第3条的新近况")
    after should not contain "第3条状态"
  }
}
