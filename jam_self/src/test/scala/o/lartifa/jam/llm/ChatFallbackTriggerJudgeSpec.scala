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
import scala.jdk.CollectionConverters.*

class ChatFallbackTriggerJudgeSpec extends AnyFlatSpec with Matchers {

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

  private def baseConfig: LlmChatConfig =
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
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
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
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      observePersonMemory = (_, _, _) => ZIO.unit,
    )

  "ChatFallbackService NameOnly" should "honor ReplyJudge Skip and not send" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9201L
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
      ): Task[String] = ZIO.succeed("不该发出去")
    }
    val service = makeService(cfg, client, (_, _, _, _, _) => ZIO.succeed(Verdict.Skip))

    run {
      for {
        // 句中提名字才是 NameOnly；句首叫名已升为 Direct
        _ <- service.maybeReply(makeGroupMsg(1L, "你们觉得艾尔菲斯今天怎样", 10L, groupId, out))
        _ <- ZIO.sleep(Duration.fromMillis(80))
      } yield ()
    }

    sent.asScala.toList shouldBe Nil
  }

  it should "still reply on NameOnly when judge says Short" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9202L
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
      ): Task[String] = ZIO.succeed("名字命中短回。")
    }
    val service = makeService(cfg, client, (_, _, _, _, _) => ZIO.succeed(Verdict.Short))

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "你们觉得艾尔菲斯会做游戏吗", 10L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("名字命中短回")
  }

  "ChatFallbackService Direct name-at-start" should "reply even when judge says Skip" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9205L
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
      ): Task[String] = ZIO.succeed("句首叫名也得应一声。")
    }
    val service = makeService(cfg, client, (_, _, _, _, _) => ZIO.succeed(Verdict.Skip))

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "艾尔菲斯，我的主人是谁", 10L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("句首叫名也得应一声")
  }

  "ChatFallbackService Direct @bot" should "reply even when judge says Skip" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9203L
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
      ): Task[String] = ZIO.succeed("艾特也得应一声。")
    }
    val service = makeService(cfg, client, (_, _, _, _, _) => ZIO.succeed(Verdict.Skip))

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(1L, "[CQ:at,qq=9] 在吗", 10L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("艾特也得应一声")
  }

  "ChatFallbackService @others + name" should "go through normal path and allow Skip" in {
    val sent = new CopyOnWriteArrayList[String]()
    val out = recordingOutbound(sent)
    val cfg = baseConfig
    val groupId = 9204L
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
      ): Task[String] = ZIO.succeed("旁人提名字不该回")
    }
    val service = makeService(cfg, client, (_, _, _, _, _) => ZIO.succeed(Verdict.Skip))

    run {
      for {
        _ <- service.maybeReply(
          makeGroupMsg(
            1L,
            "[CQ:at,qq=596973462] 你说艾尔菲斯会不会给你记小本本",
            10L,
            groupId,
            out,
          ),
        )
        _ <- ZIO.sleep(Duration.fromMillis(80))
      } yield ()
    }

    sent.asScala.toList shouldBe Nil
  }

  "ChatFallbackService" should "record outbound messageId and expand history replies without injecting hostile banter hint" in {
    val sent = new CopyOnWriteArrayList[String]()
    val recordedIds = new CopyOnWriteArrayList[(String, Long)]()
    val capturedUsers = new CopyOnWriteArrayList[String]()
    val out = new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = {
        sent.add(message)
        778899L
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
    }
    val cfg = baseConfig
    val groupId = 9205L
    val now = java.time.LocalDateTime.now()
    val botPrev = o.lartifa.jam.database.MessageRecord(
      id = 10L,
      message = "断两个月了那还能补上吗",
      messageId = 1679429553L,
      messageType = "group",
      postType = "message",
      senderId = 9L,
      selfId = 9L,
      groupId = groupId,
      timestamp = now.minusSeconds(110),
    )
    val botMid = botPrev.copy(id = 11L, message = "你们俩推来推去的", messageId = 5001L, timestamp = now.minusSeconds(40))
    val humanQuote = botPrev.copy(
      id = 12L,
      message = "[CQ:reply,id=1679429553]不能补上",
      messageId = 5002L,
      senderId = 10L,
      senderName = "花匠",
      timestamp = now.minusSeconds(30),
    )
    val botRecent = botPrev.copy(id = 13L, message = "不亏是老局哥", messageId = 5003L, timestamp = now.minusSeconds(10))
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
      ): Task[String] = ZIO.succeed {
        capturedUsers.add(user)
        "看穿你们啦"
      }
    }
    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Short),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(botRecent, humanQuote, botMid, botPrev)),
      lookupMessageById = id => ZIO.succeed(if (id == 1679429553L) Some(botPrev) else None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      observePersonMemory = (_, _, _) => ZIO.unit,
      recordBotReplyWithId = Some(( _, text, msgId) => ZIO.succeed { recordedIds.add((text, msgId)); true }),
    )

    run {
      for {
        _ <- service.maybeReply(makeGroupMsg(5004L, "[CQ:at,qq=9] 锅都给你背", 11L, groupId, out))
        _ <- awaitUntil(sent.size() >= 1 && recordedIds.size() >= 1)
      } yield ()
    }

    sent.asScala.toList shouldBe List("看穿你们啦")
    recordedIds.asScala.toList shouldBe List(("看穿你们啦", 778899L))
    capturedUsers.asScala.head should include("[引用]艾尔菲斯：断两个月了那还能补上吗")
    capturedUsers.asScala.head should not include "看穿敷衍过去"
  }
}
