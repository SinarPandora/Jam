package o.lartifa.jam.llm

import o.lartifa.jam.source.SourceLineLimit
import o.lartifa.jam.testing.TestSupport
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Task, ZIO}

import java.nio.file.Files
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/**
 * 插话跳过日志：级别、群号、占坑时长。现有回复测试只看发没发出去。
 * 级别、群号和占坑时长用源码断言；跳过是否仍发生另跑服务。
 */
class InterjectionSkipLogSpec extends AnyFlatSpec with Matchers {

  private def src(rel: String): String =
    Files.readString(SourceLineLimit.repoRoot().resolve(rel))

  "跳过日志" should "把会话占坑、思考挂起、无有效候选线和冷场忙跳过写成 INFO，并带群号" in {
    val base = src("jam_self/src/main/scala/o/lartifa/jam/llm/ChatFallbackBase.scala")
    base should include("ZIO.logInfo(s\"$detail：群=$chatKey\")")
    base should include("已占=${elapsed}毫秒")
    base should include("reason == \"无有效候选线，跳过裁判\"")
    base should include("ZIO.logInfo(s\"$reason：群=$chatKey\")")

    val orch = src("jam_self/src/main/scala/o/lartifa/jam/llm/ChatFallbackOrchestration.scala")
    orch should include("logThinkSkip(chat.serialize, \"思考进行中，暂缓后续回复，待思考结束后重跑何时回复\")")
    orch should not include "logDebug(\"思考进行中，暂缓后续回复，待思考结束后重跑何时回复\")"
    orch should include("logThinkSkip(chat.serialize, \"思考进行中，暂缓 SXDL 软命中改写，待思考结束后重跑何时回复\")")

    val inter = src("jam_self/src/main/scala/o/lartifa/jam/llm/ChatFallbackInterjection.scala")
    inter should include("logThinkSkip(chatKey, \"思考进行中，暂缓后续群级插空，待思考结束后重跑\")")
    inter should include("logBusySkip(chatKey, \"当前已有回复在生成或待发，保留窗口等待下轮\")")
    inter should include("logSkipReason(chatKey, reason)")
    inter should include("logThinkSkip(chatKey, \"思考进行中，暂缓后续回复，待思考结束后重跑何时回复\")")
    inter should include("logBusySkip(chatKey, \"当前已有回复在生成或待发，跳过这句\")")
    inter should include("logBusySkip(chatKey, \"当前已有回复处理中，跳过静音补话\")")
    inter should not include "logDebug(\"当前已有回复在生成或待发"
    inter should not include "logDebug(\"思考进行中"
    inter should not include "logDebug(\"当前已有回复处理中，跳过静音补话\")"
  }

  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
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
      burstMs = 0L,
      shortImmediateWaitMs = 0L,
      attentionMs = 0L,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      waitForThink = false,
      splitReplyInTwo = false,
      thinkCooldownMs = 0L,
      lullMs = 40L,
      interjectionBudgetEnabled = true,
      interjectionDebounceMs = 20L,
      interjectionMaxWaitMs = 40L,
      interjectionMaxPendingMsgs = 4,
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

  private def rec(id: Long, text: String, sender: Long): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = id,
      senderId = sender,
      selfId = 9L,
      postType = "message",
      timestamp = LocalDateTime.now(),
    )

  it should "still skip interjection and lull while a reply is generating" in {
    val sent = new CopyOnWriteArrayList[String]()
    val lineJudgeCalls = new AtomicInteger(0)
    val lullJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig
    val groupId = 9611L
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
      ): Task[String] = ZIO.sleep(Duration.fromMillis(180)).as("先占着坑")
    }
    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, lull, _, _, _) => {
        if (lull) lullJudgeCalls.incrementAndGet()
        ZIO.succeed(if (lull) Verdict.Short else Verdict.Skip)
      },
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Seq(rec(1L, "有人吗", 3L))),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, _, _, _, _) => {
        lineJudgeCalls.incrementAndGet()
        ZIO.succeed(Map.empty[String, LineAction])
      },
    )

    TestSupport.runZio {
      for {
        _ <- service.maybeReply(TestSupport.makeGroupMsg(1L, "[CQ:at,qq=9] 在吗", 10L, groupId, recordingOutbound(sent)))
        _ <- ZIO.sleep(Duration.fromMillis(20))
        _ <- service.maybeReply(TestSupport.makeGroupMsg(2L, "普通插一句", 11L, groupId, recordingOutbound(sent)))
        _ <- ZIO.sleep(Duration.fromMillis(80))
        _ <- TestSupport.awaitUntil(sent.size() >= 1, timeoutMs = 1500L)
      } yield ()
    }

    lineJudgeCalls.get() shouldBe 0
    lullJudgeCalls.get() shouldBe 0
    sent.asScala.toList shouldBe List("先占着坑")
  }

  it should "still skip the judge when no candidate line can be built" in {
    val sent = new CopyOnWriteArrayList[String]()
    val lineJudgeCalls = new AtomicInteger(0)
    val cfg = baseConfig.copy(lullMs = 0L)
    val groupId = 9612L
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
    val service = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => alwaysOpenGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(Nil),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, _) => ZIO.succeed(None),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, _, _, _, _) => {
        lineJudgeCalls.incrementAndGet()
        ZIO.succeed(Map.empty[String, LineAction])
      },
    )

    TestSupport.runZio {
      for {
        _ <- service.maybeReply(TestSupport.makeGroupMsg(3L, "   ", 12L, groupId, recordingOutbound(sent)))
        _ <- ZIO.sleep(Duration.fromMillis(80))
      } yield ()
    }

    lineJudgeCalls.get() shouldBe 0
    sent.asScala.toList shouldBe Nil
  }
}
