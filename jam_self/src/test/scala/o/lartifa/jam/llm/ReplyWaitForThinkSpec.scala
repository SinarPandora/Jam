package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Runtime, Task, Unsafe, ZIO}

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

class ReplyWaitForThinkSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  private def awaitUntil(cond: => Boolean, timeoutMs: Long = 2000L): Task[Unit] = {
    val start = System.currentTimeMillis()
    def loop: Task[Unit] =
      if (cond) ZIO.unit
      else if (System.currentTimeMillis() - start >= timeoutMs) ZIO.unit
      else ZIO.sleep(Duration.fromMillis(10)) *> loop
    loop
  }

  private def makeGroupMsg(id: Long, text: String, sender: Long, groupId: Long, out: OutboundGateway): GroupMessage =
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
      sender = SenderInfo(sender),
      outbound = out,
    )

  private def baseConfig(waitForThink: Boolean): LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "你是测试角色",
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
      memoryEngine = "mai_bot",
      burstMs = 0L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = waitForThink,
      splitReplyInTwo = false,
      thinkCooldownMs = 120000L,
    )

  private def noopMemory: MemoryEngine = new MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
  }

  private def alwaysOpenGate: ReplyGate = new ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
      sent.add(message)
      2L
    }
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
  }

  private def makeService(
    cfg: LlmChatConfig,
    client: OpenAiChatClient,
    replyJudge: (ChatMessage, Boolean, String, String, Set[Long]) => Task[Verdict],
  ): ChatFallbackService =
    new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = replyJudge,
      sessionAllowed = _ => true,
      thinkEnabled = () => true,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq.empty),
      lookupMessageById = _ => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      observePersonMemory = (_, _, _) => ZIO.unit,
    )

  "ChatFallbackService (waitForThink=true)" should "hold normal messages during deepThink and rerun ReplyJudge after think sends" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val judgeInputs = new CopyOnWriteArrayList[String]()
    val cfg = baseConfig(waitForThink = true)
    val groupId = 9101L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(120)).as("认真思考的回答。")
        else ZIO.succeed("后来补上的短回复。")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed {
          judgeInputs.add(turn)
          if (turn.contains("问题一")) Verdict.Deep else Verdict.Short
        },
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "问题一", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(30))
        _ <- service.maybeReply(makeGroupMsg(2L, "普通跟帖", 11L, groupId, out))
        // 思考进行中，两条都还没发出，且第二条此时尚未触发裁判
        _ = sent.asScala.toList shouldBe Nil
        _ = judgeInputs.asScala.toList shouldBe List("问题一")
        _ <- awaitUntil(sent.size() >= 2)
      } yield ()
    }

    judgeInputs.asScala.toList shouldBe List("问题一", "普通跟帖")
    sent.asScala.toList shouldBe List("认真思考的回答。", "后来补上的短回复")
  }

  it should "not interrupt deepThink on @mention when waitForThink=true, and reply after think finishes" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig(waitForThink = true)
    val groupId = 9102L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(120)).as("思考完这一句。")
        else ZIO.succeed("艾特你也在！")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed(if (turn.contains("深度问题")) Verdict.Deep else Verdict.Short),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "深度问题", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(30))
        _ <- service.maybeReply(makeGroupMsg(2L, "[CQ:at,qq=9] 在吗", 11L, groupId, out))
        _ = sent.asScala.toList shouldBe Nil
        _ <- awaitUntil(sent.size() >= 2)
      } yield ()
    }

    sent.asScala.toList shouldBe List("思考完这一句。", "艾特你也在")
  }

  it should "still rerun ReplyJudge when deepThink fails" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig(waitForThink = true)
    val groupId = 9103L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(80)) *> ZIO.fail(new RuntimeException("reflect timeout"))
        else ZIO.succeed("刚才思考挂了但我接上这句。")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed(if (turn.contains("会失败的问题")) Verdict.Deep else Verdict.Short),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "会失败的问题", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(25))
        _ <- service.maybeReply(makeGroupMsg(2L, "后面这句", 11L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("刚才思考挂了但我接上这句")
  }

  it should "coalesce multiple deferred messages and prioritize immediate trigger on rerun" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val judgeInputs = new CopyOnWriteArrayList[String]()
    val judgeCalls = new AtomicInteger(0)
    val cfg = baseConfig(waitForThink = true)
    val groupId = 9104L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(120)).as("思考结论。")
        else ZIO.succeed("优先回艾特。")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed {
          judgeCalls.incrementAndGet()
          judgeInputs.add(turn)
          if (turn.contains("主问题")) Verdict.Deep else Verdict.Short
        },
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "主问题", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(25))
        _ <- service.maybeReply(makeGroupMsg(2L, "普通插话A", 11L, groupId, out))
        _ <- service.maybeReply(makeGroupMsg(3L, "[CQ:at,qq=9] 优先问题", 12L, groupId, out))
        _ <- service.maybeReply(makeGroupMsg(4L, "普通插话B", 13L, groupId, out))
        _ <- awaitUntil(sent.size() >= 2)
      } yield ()
    }

    judgeCalls.get() shouldBe 2
    judgeInputs.asScala.toList shouldBe List("主问题", "[CQ:at,qq=9] 优先问题")
    sent.asScala.toList shouldBe List("思考结论。", "优先回艾特")
  }

  it should "also defer SXDL soft-hit rewrite during deepThink and rerun after think finishes" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val judgeInputs = new CopyOnWriteArrayList[String]()
    val cfg = baseConfig(waitForThink = true)
    val groupId = 9106L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(120)).as("思考先说完。")
        else ZIO.succeed("软命中后补。")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed {
          judgeInputs.add(turn)
          if (turn.contains("深度话题")) Verdict.Deep else Verdict.Short
        },
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "深度话题", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(25))
        _ <- service.maybeRewriteFromSxdl(makeGroupMsg(2L, "早安", 11L, groupId, out), List("早安呀"))
        _ = sent.asScala.toList shouldBe Nil
        _ <- awaitUntil(sent.size() >= 2)
      } yield ()
    }

    judgeInputs.asScala.toList shouldBe List("深度话题", "早安")
    sent.asScala.toList shouldBe List("思考先说完。", "软命中后补")
  }

  "ChatFallbackService (waitForThink=false)" should "allow @mention to interrupt ongoing deepThink as before" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig(waitForThink = false)
    val groupId = 9105L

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
      ): Task[String] =
        if (deepThink) ZIO.sleep(Duration.fromMillis(200)).as("被中途打断的思考。")
        else ZIO.succeed("直接抢答。")
    }

    val service = makeService(
      cfg,
      client,
      (_, _, _, turn, _) =>
        ZIO.succeed(if (turn.contains("慢思考")) Verdict.Deep else Verdict.Short),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "慢思考", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(30))
        _ <- service.maybeReply(makeGroupMsg(2L, "[CQ:at,qq=9] 快回", 11L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1)
        _ <- ZIO.sleep(Duration.fromMillis(200))
      } yield ()
    }

    sent.asScala.toList shouldBe List("直接抢答")
  }
}
