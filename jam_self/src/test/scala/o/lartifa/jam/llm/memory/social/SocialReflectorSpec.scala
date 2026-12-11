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
        |      "stance": "常互损的老熟人",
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
    p.stance shouldBe Some("常互损的老熟人")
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
