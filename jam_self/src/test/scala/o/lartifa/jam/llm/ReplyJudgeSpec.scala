package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyJudge.Verdict
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyJudgeSpec extends AnyFlatSpec with Matchers {

  "ReplyJudge.parse" should "read 回 and 接 as short" in {
    ReplyJudge.parse("回") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("接") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("  回吧") shouldBe Some(Verdict.Short)
    ReplyJudge.parse("可以回") shouldBe Some(Verdict.Short)
  }

  it should "prefer 不回 over 回 anywhere in the text" in {
    ReplyJudge.parse("不回") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("不接") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("还是不回吧") shouldBe Some(Verdict.Skip)
    ReplyJudge.parse("不想") shouldBe Some(Verdict.Skip)
  }

  it should "read 想 and 认真 as deep" in {
    ReplyJudge.parse("想") shouldBe Some(Verdict.Deep)
    ReplyJudge.parse("认真") shouldBe Some(Verdict.Deep)
    ReplyJudge.parse("还是想一下") shouldBe Some(Verdict.Deep)
  }

  it should "reject blank or chatter" in {
    ReplyJudge.parse("") shouldBe None
    ReplyJudge.parse("嗯好的") shouldBe None
    ReplyJudge.parse(null) shouldBe None
  }

  "ReplyJudge.silenceLine" should "tell a fresh chat from a recent reply" in {
    ReplyJudge.silenceLine(3, everSpoke = false) shouldBe "你这轮还没开口。"
    ReplyJudge.silenceLine(1, everSpoke = true) shouldBe "你刚说过话。"
    ReplyJudge.silenceLine(4, everSpoke = true) should include("4")
  }

  "ReplyJudge.buildUser" should "mark lull scenes" in {
    val text = ReplyJudge.buildUser(
      Seq("你：在吗"),
      "吃了吗",
      lull = true,
      "你刚说过话。",
      speaker = "喵君",
      clockHint = "现在是：2026年12月1日 17:03",
    )
    text should include("静了一会儿")
    text should include("喵君：吃了吗")
    text should include("你刚说过话。")
    text should include("谁：说了什么")
    text should include("不回、回 或 想")
    text.linesIterator.next() shouldBe "最近的聊天（每行都是「谁：说了什么」）："
    val lines = text.linesIterator.toList
    val clockIdx = lines.indexWhere(_.contains("现在是：2026年12月1日 17:03"))
    val outIdx = lines.indexWhere(_.contains("只输出：不回、回 或 想"))
    clockIdx should be >= 0
    outIdx should be > clockIdx
  }

  it should "label a burst as one turn with the speaker" in {
    val text = ReplyJudge.buildUser(Seq("甲：早"), "上一句\n下一句", lull = false, speaker = "暗黑大局")
    text should include("暗黑大局 连着说：上一句\n下一句")
  }

  "ReplyJudge.asideLine" should "only warn when the last reply was to someone else and still fresh" in {
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) should include(
      "旁白就别接",
    )
    ReplyJudge.asideLine(1L, 1L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 100_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(0L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 90_000L) shouldBe ""
    ReplyJudge.asideLine(1L, 2L, lastSpokeMs = 1_000L, nowMs = 2_000L, attentionMs = 0L) shouldBe ""
  }

  "ChatFallbackService.tokenBudget" should "raise rich and search ceilings" in {
    val c = LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 4,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 120,
      maxTokensRich = 320,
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
      vectorMinScore = 0.3,

      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",







      autoDream = false,
      dreamContextSize = 2,
    )
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = false) shouldBe 120
    ChatFallbackService.tokenBudget(c, rich = true, webSearch = false) shouldBe 320
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = true) shouldBe 320
  }

  "ReplyJudge.burstLine" should "warn when recent window already has 3+ collapsed bot turns" in {
    val now = java.time.LocalDateTime.now()
    def botRow(id: Long, secAgo: Long, msg: String) =
      o.lartifa.jam.database.MessageRecord(
        id = id,
        message = msg,
        messageId = id,
        messageType = "group",
        postType = "message",
        senderId = 90001L,
        selfId = 90001L,
        timestamp = now.minusSeconds(secAgo),
      )
    val twoTurns = Seq(botRow(2, 10, "b"), botRow(1, 90, "a"))
    ReplyJudge.burstLine(twoTurns, 90001L) shouldBe ""
    val threeTurns = Seq(botRow(3, 10, "c"), botRow(2, 90, "b"), botRow(1, 170, "a"))
    ReplyJudge.burstLine(threeTurns, 90001L) should include("连插了好几轮")
  }

  "ReplyJudge.parseLines" should "parse line-by-line and JSON multi-line verdicts and fall back safely" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
    val ids = List("L1", "L2", "L3", "L4")
    val parsed = ReplyJudge.parseLines(
      """L1: 点一下
        |- L2: 深追(想)
        |L3：深追
        |L4: 不回""".stripMargin,
      ids,
    )
    parsed shouldBe Map(
      "L1" -> LineAction.Light,
      "L2" -> LineAction.Deep(think = true),
      "L3" -> LineAction.Deep(think = false),
      "L4" -> LineAction.Skip,
    )

    val fromJson = ReplyJudge.parseLines(
      """{"lines":[{"id":"L1","action":"深追","think":true},{"id":"L2","action":"点一下"},{"id":"L3","action":"不回"}]}""",
      List("L1", "L2", "L3"),
    )
    fromJson shouldBe Map(
      "L1" -> LineAction.Deep(think = true),
      "L2" -> LineAction.Light,
      "L3" -> LineAction.Skip,
    )

    // 单线旧格式单字兼容
    ReplyJudge.parseLines("想", List("L1")) shouldBe Map("L1" -> LineAction.Deep(think = true))
    ReplyJudge.parseLines("回", List("L1")) shouldBe Map("L1" -> LineAction.Deep(think = false))
    ReplyJudge.parseLines("不回", List("L1")) shouldBe Map("L1" -> LineAction.Skip)

    // 多线时乱码返回空映射（由调用方当全不回）
    ReplyJudge.parseLines("嗯嗯好的", List("L1", "L2")) shouldBe Map.empty
  }

  "ReplyJudge target-aware parsing" should "strip addressee prefix so speaker nicknames never pollute action" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction

    ReplyJudge.parseDetailed("对杯子 | 不回") shouldBe Some((Some("对杯子"), Verdict.Skip))
    ReplyJudge.parseDetailed("对想想 | 回") shouldBe Some((Some("对想想"), Verdict.Short))
    ReplyJudge.parseDetailed("对不回家的猫 | 想") shouldBe Some((Some("对不回家的猫"), Verdict.Deep))
    ReplyJudge.parseDetailed("[对大家] 回") shouldBe Some((Some("对大家"), Verdict.Short))

    val detailed = ReplyJudge.parseLinesDetailed(
      """L1: 对杯子 | 不回
        |L2: 对想想 | 点一下
        |L3: 对不回家的猫 | 深追(想)
        |L4: [对我] 深追""".stripMargin,
      List("L1", "L2", "L3", "L4"),
    )
    detailed shouldBe Map(
      "L1" -> ReplyJudge.ParsedLineDecision(LineAction.Skip, Some("对杯子")),
      "L2" -> ReplyJudge.ParsedLineDecision(LineAction.Light, Some("对想想")),
      "L3" -> ReplyJudge.ParsedLineDecision(LineAction.Deep(think = true), Some("对不回家的猫")),
      "L4" -> ReplyJudge.ParsedLineDecision(LineAction.Deep(think = false), Some("对我")),
    )

    val fromJson = ReplyJudge.parseLinesDetailed(
      """{"lines":[{"id":"L1","target":"对杯子","action":"不回"},{"id":"L2","target":"对大家","action":"点一下"}]}""",
      List("L1", "L2"),
    )
    fromJson shouldBe Map(
      "L1" -> ReplyJudge.ParsedLineDecision(LineAction.Skip, Some("对杯子")),
      "L2" -> ReplyJudge.ParsedLineDecision(LineAction.Light, Some("对大家")),
    )
  }

  "ReplyJudge.decideLines and decide" should "unify preferred names in history so speaker identity stays consistent" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
    import o.lartifa.jam.onebot.protocol.api.OutboundGateway
    import o.lartifa.jam.testing.TestSupport
    import zio.{Task, ZIO}

    val now = java.time.LocalDateTime.now()
    val hist = Seq(
      o.lartifa.jam.database.MessageRecord(
        id = 2L,
        message = "或者直接屏蔽那个群",
        messageId = 202L,
        messageType = "group",
        postType = "message",
        senderId = 1002L,
        senderName = "大菜狗",
        selfId = 9L,
        timestamp = now.minusSeconds(5),
      ),
      o.lartifa.jam.database.MessageRecord(
        id = 1L,
        message = "我都没了还赖什么呀",
        messageId = 201L,
        messageType = "group",
        postType = "message",
        senderId = 9L,
        senderName = "艾尔菲斯",
        selfId = 9L,
        timestamp = now.minusSeconds(15),
      ),
    )

    val out = new OutboundGateway {
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }
    val ev = TestSupport.makeGroupMsg(203L, "群号有吗", 1001L, 8888L, out, nickname = Some("Sinar"))
    val dummyCfg = LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "p",
      contextSize = 6,
      temperature = 0.5,
      timeoutMs = 1000,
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
      vectorMinScore = 0.3,
      visionMaxBytes = 0,
      visionMaxSide = 0,
      visionMaxCount = 0,
      visionDetail = "low",
      autoDream = false,
      dreamContextSize = 2,
    )

    val capturedMultiUser = new java.util.concurrent.atomic.AtomicReference[String]("")
    val multiClient = new OpenAiChatClient(() => dummyCfg) {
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
        capturedMultiUser.set(user)
        ZIO.succeed("L1: 对杯子 | 不回")
      }
    }
    val cand = TopicLineGrouper.CandidateLine("L1", 203L, 1001L, List("喵君"), List("喵君：群号有吗"), true, false, true, 1, 1L)
    val preferred = Map(1002L -> "杯子", 1001L -> "喵君")

    val multiRes = TestSupport.runZio {
      ReplyJudge.decideLines(
        event = ev,
        candidates = List(cand),
        historyOverride = Some(hist),
        preferredNamesLookup = _ => ZIO.succeed(preferred),
        client = multiClient,
        cfg = () => dummyCfg,
      )
    }
    multiRes shouldBe Map("L1" -> LineAction.Skip)
    capturedMultiUser.get() should include("杯子：或者直接屏蔽那个群")
    capturedMultiUser.get() should not include "大菜狗"

    val capturedSingleUser = new java.util.concurrent.atomic.AtomicReference[String]("")
    val capturedSingleMaxTokens = new java.util.concurrent.atomic.AtomicReference[Option[Int]](None)
    val singleClient = new OpenAiChatClient(() => dummyCfg) {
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
        capturedSingleUser.set(user)
        capturedSingleMaxTokens.set(maxTokensOverride)
        ZIO.succeed("对杯子 | 不回")
      }
    }

    val singleRes = TestSupport.runZio {
      ReplyJudge.decide(
        event = ev,
        lull = false,
        historyOverride = Some(hist),
        preferredNamesLookup = _ => ZIO.succeed(preferred),
        client = singleClient,
        cfg = () => dummyCfg,
      )
    }
    singleRes shouldBe Verdict.Skip
    capturedSingleMaxTokens.get() shouldBe Some(64)
    capturedSingleUser.get() should include("杯子：或者直接屏蔽那个群")
    capturedSingleUser.get() should include("喵君：群号有吗")
    capturedSingleUser.get() should not include "大菜狗"
  }
}
