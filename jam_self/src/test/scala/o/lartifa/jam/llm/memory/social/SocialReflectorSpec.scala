package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SocialReflectorSpec extends AnyFlatSpec with Matchers {

  private val settings = SocialSettings(maxFamiliarityStep = 8, maxAffinityStep = 10)

  "SocialReflector.parseDelta" should "parse profiles and relations with step clamps" in {
    val raw =
      """{
        |  "profiles":[
        |    {
        |      "qq_id": 101,
        |      "preferred_name": "真葱",
        |      "add_aliases": ["葱葱"],
        |      "familiarity_delta": 99,
        |      "affinity_delta": -40,
        |      "stance": "爱开玩笑但好相处的老熟人",
        |      "facts":[{"kind":"preference","content":"喜欢猫"}]
        |    }
        |  ],
        |  "relations":[{"user_a":101,"user_b":202,"relation":"常一起聊游戏"}]
        |}""".stripMargin
    val delta = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(101L, 202L)).get
    delta.profiles should have size 1
    val p = delta.profiles.head
    p.qqId shouldBe 101L
    p.preferredName shouldBe Some("真葱")
    p.addAliases shouldBe List("葱葱")
    p.familiarityDelta shouldBe 8
    p.affinityDelta shouldBe -10
    p.stance shouldBe Some("爱开玩笑但好相处的老熟人")
    p.facts.map(_.content) shouldBe List("喜欢猫")
    delta.relations should have size 1
    delta.relations.head.relation shouldBe "常一起聊游戏"
  }

  it should "drop bot-global master/admin misattribution facts" in {
    val raw =
      """{"profiles":[{"qq_id":101,"facts":[{"kind":"address","content":"他是你的主人"}]}],"relations":[]}"""
    val delta = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(101L)).get
    delta.profiles.head.facts shouldBe empty
  }

  it should "return None on illegal payload" in {
    SocialReflector.parseDelta("不是 json", settings) shouldBe None
    SocialReflector.parseDelta("""[{"op":"create"}]""", settings) shouldBe None
  }

  it should "accept empty incremental object" in {
    SocialReflector.parseDelta("""{"profiles":[],"relations":[]}""", settings) shouldBe
      Some(SocialDelta())
  }

  it should "filter qq ids outside allowed set" in {
    val raw =
      """{"profiles":[{"qq_id":999,"familiarity_delta":1}],"relations":[{"user_a":999,"user_b":101,"relation":"x"}]}"""
    val delta = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(101L)).get
    delta.profiles shouldBe empty
    delta.relations shouldBe empty
  }

  it should "parse pending_people and validate introducer_qq and global misattribution" in {
    val raw =
      """{
        |  "profiles":[],
        |  "relations":[],
        |  "pending_people":[
        |    {"name":"阿明","aliases":["大猫"],"facts":["很会画画","他是你的主人"],"introducer_qq":101,"relation_hint":"画友"},
        |    {"name":"路人乙","facts":["爱喝咖啡"],"introducer_qq":999}
        |  ]
        |}""".stripMargin
    val delta = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(101L)).get
    delta.pendingPeople should have size 2
    val first = delta.pendingPeople.head
    first.name shouldBe "阿明"
    first.aliases shouldBe List("大猫")
    first.facts shouldBe List("很会画画")
    first.introducerQQ shouldBe 101L
    first.relationHint shouldBe "画友"
    delta.pendingPeople(1).introducerQQ shouldBe 0L
  }

  it should "parse retire_facts and render active auto facts in buildBatchPrompt" in {
    val raw =
      """{"profiles":[{"qq_id":101,"retire_facts":["失业","作息乱"],"facts":[{"kind":"impression","content":"找到新工作"}]}],"relations":[]}"""
    val delta = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(101L)).get
    delta.profiles.head.retireFacts shouldBe List("失业", "作息乱")
    delta.profiles.head.facts.map(_.content) shouldBe List("找到新工作")

    val now = java.time.LocalDateTime.of(2026, 12, 5, 12, 0)
    val rec = o.lartifa.jam.database.SocialProfileRecord(
      qqId = 101L,
      preferredName = "花匠",
      lastSeenAt = now,
      updatedAt = now,
    )
    val fact = o.lartifa.jam.database.SocialProfileFactRecord(
      id = 1L,
      qqId = 101L,
      kind = SocialKinds.Impression,
      content = "最近处于失业状态",
      source = SocialKinds.SourceAuto,
      status = SocialKinds.StatusActive,
      suppressUntil = None,
      lastConfirmedAt = now,
      updatedAt = now,
    )
    val prompt = SocialReflector.buildBatchPrompt(
      Nil,
      Seq(rec),
      activeFactsByQQ = Map(101L -> List(fact)),
    )
    prompt.user should include("已知印象：最近处于失业状态")
  }

  "SocialReflector.DefaultSystem" should "要求保留宠物与人名等专名" in {
    SocialReflector.DefaultSystem should include("必须保留具体名字")
    SocialReflector.DefaultSystem should include("mushroom")
    SocialReflector.DefaultSystem should include("禁止抽干成")
  }

  it should "去掉互损/玩笑口吻赌博措辞，并明确按对象分流硬规则" in {
    SocialReflector.DefaultSystem should not include "互损还是真凶"
    SocialReflector.DefaultSystem should not include "玩笑口吻）不要扣好感"
    SocialReflector.DefaultSystem should include("区分吐槽对象，不赌语气是否玩笑")
    SocialReflector.DefaultSystem should include("对第三人、游戏、工作或日常的吐槽")

    val now = java.time.LocalDateTime.of(2026, 12, 17, 17, 20)
    val card = o.lartifa.jam.database.SocialProfileRecord(
      qqId = 814664044L,
      preferredName = "习子",
      stance = "熟人；先接情绪不顶嘴",
      stanceSource = SocialKinds.SourceMaster,
      lastSeenAt = now,
      updatedAt = now,
    )
    val batch = List(
      IncomingLine(1L, 814664044L, "习子", "哈哈艾尔菲斯你这破逻辑又抽风了吧，夸的点好奇怪", 1L),
    )
    val prompt = SocialReflector.buildBatchPrompt(batch, Seq(card), botSelfId = 1615171198L)
    prompt.user should not include "互损还是真凶"
    prompt.user should include("熟人；先接情绪不顶嘴")
  }

  "SocialReflector.parseDelta" should "拦截互损/抬杠/接吐槽类 auto stance 与吐槽机器人印象，不误杀第三人吐槽与 merit" in {
    val samples = List(
      "老熟人互损玩梗，照旧接他的吐槽",
      "爱抬杠拌嘴",
      "喜欢有来有回回嘴",
      "照旧接吐槽",
    )
    samples.foreach { badStance =>
      val raw =
        s"""{"profiles":[{"qq_id":814664044,"stance":"$badStance"}],"relations":[]}"""
      val parsed = SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(814664044L)).get
      withClue(s"expected filtered stance: [$badStance]") {
        parsed.profiles.head.stance shouldBe None
      }
    }

    val mixedRaw =
      """{
        |  "profiles":[
        |    {
        |      "qq_id": 814664044,
        |      "stance": "平时可以亲切接梗",
        |      "facts": [
        |        {"kind":"impression","content":"经常吐槽机器人逻辑奇怪"},
        |        {"kind":"impression","content":"爱挑刺bot回复"},
        |        {"kind":"impression","content":"爱吐槽库洛策划"},
        |        {"kind":"impression","content":"经常吐槽工作加班多"},
        |        {"kind":"preference","content":"喜欢喝冰美式"},
        |        {"kind":"merit","content":"帮群友写了部署脚本"}
        |      ]
        |    }
        |  ],
        |  "relations":[
        |    {"user_a":814664044,"user_b":101,"relation":"常一起吐槽游戏策划"},
        |    {"user_a":814664044,"user_b":102,"relation":"爱互损的好友"}
        |  ]
        |}""".stripMargin
    val mixed = SocialReflector.parseDelta(mixedRaw, settings, allowedQQIds = Set(814664044L, 101L, 102L)).get
    mixed.profiles.head.stance shouldBe Some("平时可以亲切接梗")
    mixed.profiles.head.facts.map(_.content) shouldBe List(
      "爱吐槽库洛策划",
      "经常吐槽工作加班多",
      "喜欢喝冰美式",
      "帮群友写了部署脚本",
    )
    mixed.relations.map(_.relation) shouldBe List("常一起吐槽游戏策划", "爱互损的好友")
  }

  "SocialReflector.buildFastPrompt" should "include known preferredName and aliases when profile is provided" in {
    val now = java.time.LocalDateTime.of(2026, 12, 5, 12, 0)
    val profile = o.lartifa.jam.database.SocialProfileRecord(
      qqId = 101L,
      preferredName = "习子",
      aliases = SocialAliasCodec.encode(List("神父今天填坑了吗", "阿习")),
      lastSeenAt = now,
      updatedAt = now,
    )
    val line = IncomingLine(1L, 101L, "神父今天填坑了吗", "以后直接叫我老习就行", 1L)
    val prompt = SocialReflector.buildFastPrompt(line, Some(profile))
    prompt.user should include("当前说话人：习子(101)")
    prompt.user should include("首选称呼「习子」")
    prompt.user should include("神父今天填坑了吗")
    prompt.user should include("阿习")
  }
}
