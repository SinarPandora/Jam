package o.lartifa.jam.pool

import o.lartifa.jam.testing.TestSupport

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
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.blocks.sql.zio.TransactorZIO
import zio.blocks.sql.SqlDialect
import _root_.zio.{Runtime, Task, Unsafe}

import java.time.LocalDateTime
import java.util.UUID

class SocialMemoryPoolSpec extends AnyFlatSpec with Matchers {



  private def withPool[A](body: SocialMemoryPool => A): A = {
    Class.forName("org.h2.Driver")
    val cfg = new HikariConfig()
    cfg.setJdbcUrl(
      s"jdbc:h2:mem:jam-social-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
      body(new SocialMemoryPool(xa))
    } finally ds.close()
  }

  "SocialMemoryPool" should "touch speaker and merge observed names into aliases" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 10, 0)
    TestSupport.runZio(pool.touchSpeaker(101L, "真葱", now))
    val first = TestSupport.runZio(pool.getProfile(101L)).get
    first.preferredName shouldBe "真葱"
    first.aliases should include("真葱")
    first.interactionCount shouldBe 1
    first.familiarity shouldBe 10

    TestSupport.runZio(pool.touchSpeaker(101L, "葱葱", now.plusMinutes(1)))
    val second = TestSupport.runZio(pool.getProfile(101L)).get
    second.preferredName shouldBe "真葱"
    second.aliases should include("葱葱")
    second.interactionCount shouldBe 2
  }

  it should "normalize relation pairs and require evidence for auto recall" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 11, 0)
    val settings = SocialSettings()
    val chat = ChatInfo("group", 55L)
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          relations = List(
            SocialRelationDelta(
              202L,
              101L,
              "常一起聊游戏",
              scope = SocialKinds.ScopeChat,
              sourceChat = chat.serialize,
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    val once = TestSupport.runZio(pool.listRelationsAmong(Seq(101L, 202L), minEvidence = 2, chat))
    once shouldBe empty

    val raw = TestSupport.runZio(pool.listRelationsFor(101L, chat))
    raw should have size 1
    raw.head.userA shouldBe 101L
    raw.head.userB shouldBe 202L
    raw.head.evidenceCount shouldBe 1

    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          relations = List(
            SocialRelationDelta(
              101L,
              202L,
              "常一起聊游戏",
              scope = SocialKinds.ScopeChat,
              sourceChat = chat.serialize,
            ),
          ),
        ),
        settings,
        now.plusMinutes(2),
      ),
    )
    val twice = TestSupport.runZio(pool.listRelationsAmong(Seq(101L, 202L), minEvidence = 2, chat))
    twice.map(_.relation) shouldBe List("常一起聊游戏")
    twice.head.evidenceCount shouldBe 2
  }

  it should "honor suppress window against auto fact rewrite" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 12, 0)
    val settings = SocialSettings(suppressTtlDays = 30)
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 303L,
              facts = List(SocialFactDraft(303L, SocialKinds.Preference, "喜欢香菜")),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(pool.listActiveFactsFor(303L)).map(_.content) shouldBe List("喜欢香菜")

    TestSupport.runZio(pool.suppressByKeyword(303L, "香菜", settings.suppressTtlDays, now))
    TestSupport.runZio(pool.listActiveFactsFor(303L)) shouldBe empty

    val suppressions = TestSupport.runZio(pool.listActiveSuppressionTerms(Seq(303L), now.plusDays(1)))
    suppressions(303L).exists(_.contains("香菜")) shouldBe true

    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 303L,
              facts = List(SocialFactDraft(303L, SocialKinds.Preference, "喜欢香菜")),
            ),
          ),
        ),
        settings,
        now.plusDays(1),
      ),
    )
    TestSupport.runZio(pool.listActiveFactsFor(303L)) shouldBe empty
  }

  it should "lock master stance against auto overwrite" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 13, 0)
    TestSupport.runZio(pool.setMasterStance(404L, "主人定的口吻"))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(qqId = 404L, stance = Some("模型想改的口吻"), familiarityDelta = 3),
          ),
        ),
        SocialSettings(),
        now,
      ),
    )
    val p = TestSupport.runZio(pool.getProfile(404L)).get
    p.stance shouldBe "主人定的口吻"
    p.stanceSource shouldBe SocialKinds.SourceMaster
    p.familiarity shouldBe 13
    // setMasterStance + applyDelta 不应把 interactionCount 虚增
    p.interactionCount shouldBe 0
  }

  it should "not double-count interactionCount when applyDelta runs after touchSpeaker" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 14, 0)
    TestSupport.runZio(pool.touchSpeaker(505L, "花匠", now))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(SocialProfileDelta(qqId = 505L, familiarityDelta = 2)),
        ),
        SocialSettings(),
        now.plusSeconds(5),
      ),
    )
    TestSupport.runZio(pool.addMasterFact(505L, "喜欢喝茶"))
    TestSupport.runZio(pool.getProfile(505L)).get.interactionCount shouldBe 1
  }

  it should "not block unrelated short facts when a long suppression note exists" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 15, 0)
    val settings = SocialSettings(suppressTtlDays = 30)
    TestSupport.runZio(pool.suppressByKeyword(606L, "别提他去年的猫粮创业失败", settings.suppressTtlDays, now))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 606L,
              facts = List(SocialFactDraft(606L, SocialKinds.Preference, "喜欢猫")),
            ),
          ),
        ),
        settings,
        now.plusMinutes(5),
      ),
    )
    TestSupport.runZio(pool.listActiveFactsFor(606L)).map(_.content) shouldBe List("喜欢猫")
  }

  it should "upsert, claim, and expire pending profiles per chat" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 16, 0)
    val chat = ChatInfo("group", 88L)
    val otherChat = ChatInfo("group", 99L)
    TestSupport.runZio(
      pool.upsertPending(
        chat,
        SocialPendingDelta(
          name = "阿明",
          aliases = List("大猫"),
          facts = List("很会画画"),
          introducerQQ = 101L,
          relationHint = "画友",
        ),
        now,
      ),
    )
    // 同群同名再次补充应合并而非重复建行
    TestSupport.runZio(
      pool.upsertPending(
        chat,
        SocialPendingDelta(
          name = "大猫",
          facts = List("爱喝美式"),
        ),
        now.plusMinutes(2),
      ),
    )
    val list = TestSupport.runZio(pool.listPending(chat))
    list should have size 1
    list.head.facts should include("很会画画")
    list.head.facts should include("爱喝美式")
    TestSupport.runZio(pool.listPending(otherChat)) shouldBe empty

    // 707 顶着「大猫」现身，精准认领并迁移到正式档案 + 关系边
    val claimed = TestSupport.runZio(pool.claimPendingForSpeaker(chat, 707L, List("大猫"), SocialSettings(), now.plusMinutes(5)))
    claimed shouldBe 1
    TestSupport.runZio(pool.listPending(chat)) shouldBe empty
    TestSupport.runZio(pool.getProfile(707L)).map(_.preferredName) shouldBe Some("阿明")
    TestSupport.runZio(pool.listActiveFactsFor(707L, chat)).map(_.content) should contain allOf ("很会画画", "爱喝美式")
    TestSupport.runZio(pool.listRelationsFor(707L, chat)).map(_.relation) shouldBe List("画友")

    // 过期清理
    TestSupport.runZio(pool.upsertPending(chat, SocialPendingDelta(name = "旧路人", facts = List("路过")), now.minusDays(40)))
    TestSupport.runZio(pool.expireOldPending(30, now)) shouldBe 1
    TestSupport.runZio(pool.listPending(chat)) shouldBe empty
  }

  it should "hide chat-scoped facts and relations from other chats and private" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 18, 0)
    val groupA = ChatInfo("group", 11L)
    val groupB = ChatInfo("group", 22L)
    val dm = ChatInfo("private", 909L)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 909L,
              facts = List(
                SocialFactDraft(
                  qqId = 909L,
                  kind = SocialKinds.Impression,
                  content = "小圈子里被吐槽",
                  scope = SocialKinds.ScopeChat,
                  sourceChat = groupA.serialize,
                ),
                SocialFactDraft(
                  qqId = 909L,
                  kind = SocialKinds.Address,
                  content = "叫我九零九",
                  scope = SocialKinds.ScopeGlobal,
                ),
              ),
            ),
          ),
          relations = List(
            SocialRelationDelta(
              userA = 101L,
              userB = 909L,
              relation = "同班",
              scope = SocialKinds.ScopeChat,
              sourceChat = groupA.serialize,
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(pool.listActiveFactsFor(909L, groupA)).map(_.content) should contain allOf ("小圈子里被吐槽", "叫我九零九")
    TestSupport.runZio(pool.listActiveFactsFor(909L, groupB)).map(_.content) shouldBe List("叫我九零九")
    TestSupport.runZio(pool.listActiveFactsFor(909L, dm)).map(_.content) shouldBe List("叫我九零九")
    TestSupport.runZio(pool.listRelationsAmong(List(101L, 909L), 1, groupA)).map(_.relation) shouldBe List("同班")
    TestSupport.runZio(pool.listRelationsAmong(List(101L, 909L), 1, groupB)) shouldBe empty
    TestSupport.runZio(pool.listRelationsAmong(List(101L, 909L), 1, dm)) shouldBe empty

    // 开放挑人：只认本群 chat 域证据；全局-only / 别群不算
    TestSupport.runZio(pool.listQqIdsKnownInChat(groupA)).sorted shouldBe List(101L, 909L).sorted
    TestSupport.runZio(pool.listQqIdsKnownInChat(groupB)) shouldBe empty
    TestSupport.runZio(pool.listQqIdsKnownInChat(dm)) shouldBe empty
  }

  it should "upgrade relation to global after two chats observe it" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 19, 0)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          relations = List(
            SocialRelationDelta(201L, 202L, "室友", SocialKinds.SourceAuto, SocialKinds.ScopeChat, "group_1"),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          relations = List(
            SocialRelationDelta(201L, 202L, "室友", SocialKinds.SourceAuto, SocialKinds.ScopeChat, "group_2"),
          ),
        ),
        settings,
        now.plusMinutes(1),
      ),
    )
    val rel = TestSupport.runZio(pool.listRelationsAmong(List(201L, 202L), 1, ChatInfo("private", 201L))).head
    rel.scope shouldBe SocialKinds.ScopeGlobal
    rel.relation shouldBe "室友"

    // 私聊对象是 999L 时，即使 201-202 是 global 关系也不应被带入 999L 的私聊
    TestSupport.runZio(pool.listRelationsAmong(List(201L, 202L, 999L), 1, ChatInfo("private", 999L))) shouldBe empty
  }

  it should "remove aliases, suppress write-back precisely, protect master-locked preferredName, and hard-lock bot preferred name" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 19, 0)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 814L,
              preferredName = Some("神父"),
              addAliases = List("神父", "神父今天填坑了吗", "兔子"),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(pool.removeAliasesAndSuppress(814L, List("神父", "神父今天填坑了吗"), 30, now, fromMaster = true))
    val after = TestSupport.runZio(pool.getProfile(814L)).get
    after.preferredName shouldBe ""
    after.aliases shouldBe "兔子"
    TestSupport.runZio(pool.isAliasSuppressed(814L, "神父今天填坑了吗", now)) shouldBe true
    // 长抑制词不应误伤无关短名片
    TestSupport.runZio(pool.isAliasSuppressed(814L, "今天", now)) shouldBe false
    TestSupport.runZio(pool.touchSpeaker(814L, "神父今天填坑了吗", now.plusMinutes(1)))
    TestSupport.runZio(pool.getProfile(814L)).get.aliases shouldBe "兔子"

    // 主人锁定首选称呼后，自动反思和自动删外号都不得覆写或清空，且内部锁标不暴露给 prompt 事实列表
    TestSupport.runZio(pool.setPreferredName(814L, "习"))
    TestSupport.runZio(pool.listActiveFactsFor(814L)).exists(_.content.contains("首选称呼锁定")) shouldBe false
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 814L,
              preferredName = Some("乱改名"),
              removeAliases = List("习"),
            ),
          ),
        ),
        settings,
        now.plusMinutes(2),
      ),
    )
    TestSupport.runZio(pool.getProfile(814L)).get.preferredName shouldBe "习"

    // Bot 硬锁本名；即使后续传入空 botName 也不清空已有本名
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 9L,
              preferredName = Some("花匠"),
              addAliases = List("小艾"),
              familiarityDelta = 20,
            ),
          ),
        ),
        settings,
        now,
        botSelfId = 9L,
        botName = "艾尔菲斯",
      ),
    )
    val bot = TestSupport.runZio(pool.getProfile(9L)).get
    bot.preferredName shouldBe "艾尔菲斯"
    bot.aliases shouldBe "小艾"

    TestSupport.runZio(pool.touchSpeaker(9L, "别的名字", now.plusMinutes(3), botSelfId = 9L, botName = ""))
    TestSupport.runZio(pool.getProfile(9L)).get.preferredName shouldBe "艾尔菲斯"
  }

  it should "drop suppressed aliases when applyDelta merges addAliases" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 8, 12, 0)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 814L,
              preferredName = Some("习子"),
              addAliases = List("习", "兔子", "兔"),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(pool.setPreferredName(814L, "习子"))
    TestSupport.runZio(pool.removeAliasesAndSuppress(814L, List("神父", "神父今天填坑了吗"), 30, now, fromMaster = true))
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 814L,
              preferredName = Some("乱改"),
              addAliases = List("神父", "神父今天填坑了吗", "小兔"),
            ),
          ),
        ),
        settings,
        now.plusMinutes(1),
      ),
    )
    val after = TestSupport.runZio(pool.getProfile(814L)).get
    after.preferredName shouldBe "习子"
    val aliases = SocialAliasCodec.decode(after.aliases)
    aliases should contain("小兔")
    aliases should contain("兔子")
    aliases.exists(a => a.contains("神父")) shouldBe false
  }

  it should "move nickname-only facts into aliases and suppress related impressions when removing alias" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 20, 0)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 527L,
              preferredName = Some("暗黑大局"),
              addAliases = List("局哥"),
              facts = List(
                SocialFactDraft(527L, SocialKinds.Impression, "被群友叫色魔的玩梗外号"),
                SocialFactDraft(527L, SocialKinds.Preference, "常拿三国杀玩梗"),
                SocialFactDraft(
                  527L,
                  SocialKinds.Address,
                  "可称呼为局哥、大局；“结局”只在叫名字的语境下指他，讨论游戏结局时是普通词义",
                ),
              ),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    val before = TestSupport.runZio(pool.getProfile(527L)).get
    SocialAliasCodec.decode(before.aliases) should contain allOf ("局哥", "色魔")
    val factsBefore = TestSupport.runZio(pool.listActiveFactsFor(527L)).map(_.content)
    factsBefore.exists(_.contains("色魔")) shouldBe false
    factsBefore.exists(_.contains("三国杀")) shouldBe true
    factsBefore.exists(_.contains("语境")) shouldBe true

    TestSupport.runZio(pool.removeAliasesAndSuppress(527L, List("色魔"), 30, now.plusMinutes(1), fromMaster = true))
    SocialAliasCodec.decode(TestSupport.runZio(pool.getProfile(527L)).get.aliases) should contain("局哥")
    SocialAliasCodec.decode(TestSupport.runZio(pool.getProfile(527L)).get.aliases) should not contain "色魔"
    // 若库里仍有残留「被叫色魔」印象，删外号后也应一并收起
    TestSupport.runZio(
      pool.addMasterFact(527L, "被群友叫色魔的玩梗外号", SocialKinds.Impression),
    )
    TestSupport.runZio(pool.removeAliasesAndSuppress(527L, List("色魔"), 30, now.plusMinutes(2), fromMaster = true))
    TestSupport.runZio(pool.listActiveFactsFor(527L)).exists(_.content.contains("色魔")) shouldBe false
    TestSupport.runZio(pool.listActiveFactsFor(527L)).exists(_.content.contains("三国杀")) shouldBe true
  }

  it should "collapse chat preference covered by global, keep chat impressions isolated, and never pollute suppression blocklist" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 22, 10)
    val groupA = ChatInfo("group", 111L)
    val groupB = ChatInfo("group", 222L)
    val settings = SocialSettings()
    TestSupport.runZio(pool.setPreferredName(3985L, "马雅茹"))
    // 先写入本群 preference，后写入包含它的 global preference
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 3985L,
              facts = List(
                SocialFactDraft(3985L, SocialKinds.Preference, "喜欢窝在被炉里", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
                SocialFactDraft(3985L, SocialKinds.Impression, "喜欢自称邪恶的快乐触手", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
                SocialFactDraft(3985L, SocialKinds.Impression, "群B评价：专业靠谱", scope = SocialKinds.ScopeChat, sourceChat = groupB.serialize),
              ),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 3985L,
              facts = List(
                SocialFactDraft(3985L, SocialKinds.Preference, "喜欢窝在被炉里，但一陷进去五分钟就犯困", scope = SocialKinds.ScopeGlobal),
              ),
            ),
          ),
        ),
        settings,
        now.plusMinutes(1),
      ),
    )

    val dropped = TestSupport.runZio(pool.collapseNearDuplicateAutoFacts(3985L))
    dropped shouldBe 1

    // global 留着；groupA 冗余 preference 被收起；groupA/groupB 各自 impression 仍在；主锁仍在
    TestSupport.runZio(pool.listActiveFactsFor(3985L, groupB)).map(_.content) should contain theSameElementsAs List(
      "喜欢窝在被炉里，但一陷进去五分钟就犯困",
      "群B评价：专业靠谱",
    )
    TestSupport.runZio(pool.listActiveFactsFor(3985L, groupA)).map(_.content) should contain theSameElementsAs List(
      "喜欢窝在被炉里，但一陷进去五分钟就犯困",
      "喜欢自称邪恶的快乐触手",
    )
    TestSupport.runZio(pool.hasMasterLockedName(3985L)) shouldBe true
    // 淘汰的短句不得写入 suppressed 黑名单，后续仍可写入含该词的新事实
    TestSupport.runZio(pool.listActiveSuppressionTerms(List(3985L), now.plusMinutes(2))).getOrElse(3985L, Nil) shouldBe empty
  }

  it should "not downgrade an existing global fact when later observed in chat, nor cross-overwrite different chats" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 3, 22, 15)
    val groupA = ChatInfo("group", 101L)
    val groupB = ChatInfo("group", 202L)
    val settings = SocialSettings()
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 4001L,
              facts = List(
                SocialFactDraft(4001L, SocialKinds.Preference, "平常说中文", scope = SocialKinds.ScopeGlobal),
                SocialFactDraft(4001L, SocialKinds.Impression, "发言有梗", scope = SocialKinds.ScopeChat, sourceChat = groupA.serialize),
              ),
            ),
          ),
        ),
        settings,
        now,
      ),
    )
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(
          profiles = List(
            SocialProfileDelta(
              qqId = 4001L,
              facts = List(
                SocialFactDraft(4001L, SocialKinds.Preference, "平常说中文", scope = SocialKinds.ScopeChat, sourceChat = groupB.serialize),
                SocialFactDraft(4001L, SocialKinds.Impression, "发言有梗", scope = SocialKinds.ScopeChat, sourceChat = groupB.serialize),
              ),
            ),
          ),
        ),
        settings,
        now.plusMinutes(1),
      ),
    )
    TestSupport.runZio(pool.listActiveFactsFor(4001L, groupA)).map(_.content) should contain allOf ("平常说中文", "发言有梗")
    TestSupport.runZio(pool.listActiveFactsFor(4001L, groupB)).map(_.content) should contain allOf ("平常说中文", "发言有梗")
    // 各自群仍保留自己的 impression（无来源会话）
    TestSupport.runZio(pool.listActiveFactsFor(4001L, ChatInfo("private", 4001L))).map(_.content) shouldBe List("平常说中文")
  }

  "SocialMemoryPool forgetting lifecycle" should "retire stale auto facts and relations by tiered idle days while protecting master and suppressed rows" in withPool { pool =>
    val now = LocalDateTime.of(2026, 12, 5, 2, 0)
    val settings = SocialSettings(
      impressionIdleDays = 7,
      preferenceIdleDays = 21,
      addressIdleDays = 90,
      relationIdleDays = 30,
      strongRelationIdleDays = 90,
    )
    // 过期与未过期的各类 auto 事实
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
    // 把 5001<->5003 叠到 evidence=3 且设为 40 天前
    TestSupport.runZio(pool.applyDelta(SocialDelta(relations = List(SocialRelationDelta(5001L, 5003L, "40天前强关系", scope = SocialKinds.ScopeGlobal))), settings, now.minusDays(41)))
    TestSupport.runZio(pool.applyDelta(SocialDelta(relations = List(SocialRelationDelta(5001L, 5003L, "40天前强关系", scope = SocialKinds.ScopeGlobal))), settings, now.minusDays(40)))
    // 重新写入 8天前旧评价 与 25天前旧喜好 到对应时间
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
    // 新确认的 3 天前评价、10 天前喜好、master 条目均应留下
    TestSupport.runZio(
      pool.applyDelta(
        SocialDelta(profiles = List(SocialProfileDelta(5001L, facts = List(SocialFactDraft(5001L, SocialKinds.Impression, "3天前新评价"))))),
        settings,
        now.minusDays(3),
      ),
    )
    TestSupport.runZio(pool.addMasterFact(5001L, "主人录入永不过期", SocialKinds.Impression))

    val retiredFacts = TestSupport.runZio(pool.retireStaleAutoFacts(settings, now))
    retiredFacts shouldBe 3
    TestSupport.runZio(pool.listActiveFactsFor(5001L)).map(_.content) shouldBe List("主人录入永不过期", "3天前新评价")

    val retiredRels = TestSupport.runZio(pool.retireStaleRelations(settings, now))
    retiredRels shouldBe 1
    TestSupport.runZio(pool.listRelationsAmong(List(5001L, 5002L, 5003L), minEvidence = 1)).map(_.relation) shouldBe List("40天前强关系")
  }

  it should "trim auto facts over bucket cap, retire contradicted auto facts, and cap aliases" in withPool { pool =>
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

    val prof = TestSupport.runZio(pool.getProfile(6001L)).get
    SocialAliasCodec.decode(prof.aliases) shouldBe List("正主", "外号3", "外号4")

    val trimmed = TestSupport.runZio(pool.trimFactsOverBucketCap(6001L, maxPerBucket = 2))
    trimmed shouldBe 2
    TestSupport.runZio(pool.listActiveFactsFor(6001L, group)).map(_.content) shouldBe List("主人手写永不裁", "第4条状态", "第3条状态")

    // 对话推翻旧事实：直接删匹配的 auto，不碰 master 且不写入 suppressed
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
    TestSupport.runZio(pool.listActiveFactsFor(6001L, group)).map(_.content) shouldBe List("主人手写永不裁", "替代第3条的新近况", "第4条状态")
    TestSupport.runZio(pool.listActiveSuppressionTerms(List(6001L), now.plusMinutes(11))).getOrElse(6001L, Nil) shouldBe empty
  }
}
