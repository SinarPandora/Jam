package o.lartifa.jam.llm

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Duration, Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

class ImageAttributionGuardSpec extends AnyFlatSpec with Matchers {




  private def rec(
    id: Long,
    text: String,
    msgId: Long,
    senderId: Long,
    senderName: String,
    tsMs: Long,
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = msgId,
      messageType = "group",
      postType = "message",
      senderId = senderId,
      senderName = senderName,
      selfId = 9L,
      timestamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZoneId.systemDefault()),
    )


  private val noopMemory: MemoryEngine = new MemoryEngine {
    override def dialogueContextSize: Int = 12
    override def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(
        MemoryPromptBits(
          preferredNamesByQQ = Map(
            2104971390L -> "对",
            814664044L -> "习子",
          ),
        ),
      )
    override def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = ZIO.unit
  }

  private def openGate: ReplyGate = new ReplyGate {
    override def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] = ZIO.succeed(Engage)
    override def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    override def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    override def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    override def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((0, false))
    override def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    override def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }

  private def recordingOutbound(sent: CopyOnWriteArrayList[String]): OutboundGateway =
    new OutboundGateway {
      def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = -1L
      def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = {
        sent.add(message)
        sent.size().toLong
      }
      def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
      def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String = ""): Unit = ()
    }

  private def baseConfig: LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "你是艾尔菲斯",
      contextSize = 10,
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
      visionMaxBytes = 4 * 1024 * 1024,
      visionMaxSide = 2048,
      visionMaxCount = 3,
      visionDetail = "low",
      visionDownloadMaxBytes = 1024,
      autoDream = false,
      dreamContextSize = 12,
      interjectionBudgetEnabled = true,
      interjectionDebounceMs = 20L,
      interjectionMaxWaitMs = 80L,
      interjectionMaxPendingMsgs = 8,
      typingCharsPerSec = 1000.0,
      typingMaxMs = 0,
      replyRulesPrompt = "- 人称只对准当前这条的说话人",
    )

  "ImageAttributionGuard.findMisattributedSpeaker" should "catch false image attribution to non-photo speakers and allow true senders" in {
    ImageAttributionGuard.findMisattributedSpeaker(
      "习子上班摸鱼发这玩意儿，真不怕被老板逮到啊",
      photoSenders = Set("对"),
      nonPhotoSpeakers = Set("习子", "神父今天填坑了吗"),
    ) shouldBe Some("习子")

    ImageAttributionGuard.findMisattributedSpeaker(
      "葱葱这奶奶段子属实机智嘎",
      photoSenders = Set("杯子"),
      nonPhotoSpeakers = Set("葱葱", "习子"),
    ) shouldBe Some("葱葱")

    // 真实发图人本人可以评价「你这图」
    ImageAttributionGuard.findMisattributedSpeaker(
      "杯子你这图里人家都考上研了",
      photoSenders = Set("杯子"),
      nonPhotoSpeakers = Set("葱葱"),
    ) shouldBe None

    // 未提发图归属的正常接话放行
    ImageAttributionGuard.findMisattributedSpeaker(
      "习子我要鲨了你，上班别摸鱼了",
      photoSenders = Set("对"),
      nonPhotoSpeakers = Set("习子"),
    ) shouldBe None

    // 单字名字「对」遇「对这张图」不应误杀成「对发的图」
    ImageAttributionGuard.findMisattributedSpeaker(
      "我对这张图倒是有点印象",
      photoSenders = Set("杯子"),
      nonPhotoSpeakers = Set("对"),
    ) shouldBe None
  }

  "ChatFallbackService.selectVisionSlots" should "skip unrelated other-sender historical photo when current user starts a new topic" in {
    val now = 1_765_000_000_000L
    val imgMsg = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    val slots = List(
      ChatCurrentImages.PhotoSlot(1, "对", Some("https://x/a.jpg"), None, messageId = 101L, senderId = 2104971390L),
    )
    // 最新在前的 hist：对先发图，再补一句怪图
    val hist = Seq(
      rec(2L, "看到一张我觉得应该发群里的怪图", 102L, 2104971390L, "对", now + 500L),
      rec(1L, imgMsg, 101L, 2104971390L, "对", now),
    )

    ChatFallbackService.looksLikeImageFollowup("我要鲨了你我在上班") shouldBe false
    ChatFallbackService.looksLikeImageFollowup("评价一下") shouldBe true
    ChatFallbackService.looksLikeImageFollowup("草") shouldBe true

    // 16:41 场景：习子说「我要鲨了你我在上班」，不应把对的图送给视觉
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = false,
      currentSenderId = 814664044L,
      currentPlainText = "我要鲨了你我在上班",
      slots = slots,
      historyNewestFirst = hist,
    ) shouldBe Nil

    // 多线插空里仅批准习子线时同样不送对的图
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = false,
      currentSenderId = 814664044L,
      currentPlainText = "我要鲨了你我在上班",
      slots = slots,
      historyNewestFirst = hist,
      approvedMessageIds = Some(Set(103L)),
    ) shouldBe Nil

    // 同人连发（杯子发图后追问）：保留杯子自己的图
    val beiziSlot = List(
      ChatCurrentImages.PhotoSlot(1, "杯子", Some("https://x/b.jpg"), None, messageId = 201L, senderId = 563939290L),
    )
    val beiziHist = Seq(rec(1L, imgMsg, 201L, 563939290L, "杯子", now))
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = false,
      currentSenderId = 563939290L,
      currentPlainText = "已经那么多年了？？",
      slots = beiziSlot,
      historyNewestFirst = beiziHist,
    ) shouldBe beiziSlot

    // 紧邻旁听评图（刚发完图旁边直接接「草」）：保留旁听评图
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = false,
      currentSenderId = 852619455L,
      currentPlainText = "草",
      slots = beiziSlot,
      historyNewestFirst = beiziHist,
    ) shouldBe beiziSlot
  }

  "ChatFallbackService.formatVisionSlotAttribution" should "keep speaker binding even when image download failed" in {
    val slots = List(
      ChatCurrentImages.PhotoSlot(1, "对", Some("https://x/a.jpg"), None, messageId = 101L, senderId = 2104971390L),
    )
    val text = ChatFallbackService.formatVisionSlotAttribution(slots, downloadedSlotIndices = Set.empty)
    text should include("[图片#1]")
    text should include("对")
    text should include("未附视觉图")
  }

  "ChatFallbackService" should "keep built-in attribution rules and retry away false speaker attribution in 16:41 scenario" in {
    val sent = new CopyOnWriteArrayList[String]()
    val capturedSystems = new CopyOnWriteArrayList[String]()
    val capturedUsers = new CopyOnWriteArrayList[String]()
    val calls = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val groupId = 713201079L
    val cfg = baseConfig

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
      ): Task[String] = {
        capturedSystems.add(system)
        capturedUsers.add(user)
        val n = calls.incrementAndGet()
        if (n == 1) ZIO.succeed("习子上班摸鱼发这玩意儿，真不怕被老板逮到啊")
        else ZIO.succeed("好好上班别摸鱼了")
      }
    }

    val now = System.currentTimeMillis()
    val imgMsg = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg,file_size=999999]"
    val hist = Seq(
      rec(3L, "我要鲨了你我在上班", 103L, 814664044L, "神父今天填坑了吗", now + 18000L),
      rec(2L, "看到一张我觉得应该发群里的怪图", 102L, 2104971390L, "对", now + 500L),
      rec(1L, imgMsg, 101L, 2104971390L, "对", now),
    )

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => openGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(hist),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(if (sid == 2104971390L) "对" else "习子")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed(
          lines.map { l =>
            if (l.turns.exists(_.contains("上班"))) l.id -> LineAction.Deep(false)
            else l.id -> LineAction.Skip
          }.toMap,
        ),
      visionEnabled = () => true,
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(101L, imgMsg, 2104971390L, groupId, out, timeSeconds = (now) / 1000L))
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(102L, "看到一张我觉得应该发群里的怪图", 2104971390L, groupId, out, timeSeconds = (now + 500L) / 1000L))
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(103L, "我要鲨了你我在上班", 814664044L, groupId, out, timeSeconds = (now + 18000L) / 1000L))
        // CI 全量并行时插话路径偶发慢于 4s；放宽等待，不断言内容本身
        _ <- TestSupport.awaitUntil(sent.size() >= 1, timeoutMs = 15_000L)
      } yield ()
    }

    calls.get() shouldBe 2
    capturedSystems.get(0) should include("当前说话人和发图人不是同一人时，不要把别人的图说成当前说话人发的")
    capturedUsers.get(0) should include("对：[图片#1（对发的）]")
    capturedUsers.get(0) should include("是「对」发的图")
    capturedUsers.get(1) should include("[纠偏]")
    sent.asScala.mkString shouldBe "好好上班别摸鱼了"
    sent.asScala.mkString should not include "习子上班摸鱼发这玩意儿"
  }

  it should "drop the reply completely if retry still misattributes the image sender" in {
    val sent = new CopyOnWriteArrayList[String]()
    val calls = new AtomicInteger(0)
    val out = recordingOutbound(sent)
    val groupId = 713201079L
    val cfg = baseConfig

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
      ): Task[String] = {
        calls.incrementAndGet()
        ZIO.succeed("习子上班摸鱼发这玩意儿，真不怕被老板逮到啊")
      }
    }

    val now = System.currentTimeMillis()
    val imgMsg = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg,file_size=999999]"
    val hist = Seq(
      rec(2L, "看到一张我觉得应该发群里的怪图", 102L, 2104971390L, "对", now + 500L),
      rec(1L, imgMsg, 101L, 2104971390L, "对", now),
    )

    val svc = new ChatFallbackService(
      client = client,
      cfg = () => cfg,
      debouncer = new ChatDebouncer(),
      memoryEngine = () => noopMemory,
      replyGate = () => openGate,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      sessionAllowed = _ => true,
      thinkEnabled = () => false,
      characterName = () => "艾尔菲斯",
      recentHistory = (_, _) => ZIO.succeed(hist),
      lookupMessageById = _ => ZIO.succeed(None),
      lookupSenderName = (_, sid) => ZIO.succeed(Some(if (sid == 2104971390L) "对" else "习子")),
      recordBotReply = (_, _) => ZIO.succeed(true),
      recordReplyPlaceholder = (_, _) => ZIO.succeed(true),
      replyLinesJudge = (_, lines, _, _, _) =>
        ZIO.succeed(
          lines.map { l =>
            if (l.turns.exists(_.contains("上班"))) l.id -> LineAction.Deep(false)
            else l.id -> LineAction.Skip
          }.toMap,
        ),
      visionEnabled = () => true,
    )

    TestSupport.runZio {
      for {
        _ <- svc.maybeReply(TestSupport.makeGroupMsg(103L, "我要鲨了你我在上班", 814664044L, groupId, out, timeSeconds = (now + 18000L) / 1000L))
        _ <- TestSupport.awaitUntil(calls.get() >= 2, timeoutMs = 15_000L)
        _ <- ZIO.sleep(Duration.fromMillis(100))
      } yield ()
    }

    calls.get() shouldBe 2
    sent.size() shouldBe 0
  }

  "ChatFallbackService.collectApprovedPhotoIds" should "keep speaker's own recent photo and followup photo bursts across split lines" in {
    val now = 1_765_000_000_000L
    val imgA = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    val imgB = "[CQ:image,file=b.jpg,sub_type=0,url=https://x/b.jpg]"
    val duckId = 540893205L
    val mayaruId = 3985404603L
    val hist = Seq(
      rec(4L, "气冷抖了", 204L, mayaruId, "马雅茹", now + 40_000L),
      rec(3L, "草", 203L, duckId, "欢迎来到鸭餐馆", now + 38_000L),
      rec(2L, imgB, 202L, mayaruId, "马雅茹", now + 2_000L),
      rec(1L, imgA, 201L, mayaruId, "马雅茹", now),
    )

    // 1. 说话人前缀被正确剥离，长昵称下的短反应也能识别为追图跟评
    ChatFallbackService.stripTurnSpeakerPrefix("欢迎来到鸭餐馆：草") shouldBe "草"
    ChatFallbackService.looksLikeImageFollowup(
      ChatFallbackService.stripTurnSpeakerPrefix("欢迎来到鸭餐馆：草"),
    ) shouldBe true

    // 2. 马雅茹的话头被拆进独立线（只含 204L），她自己最近 5 条里的图 201L/202L 仍应入选
    val mayaruLine = TopicLineGrouper.CandidateLine(
      id = "L2",
      lastMessageId = 204L,
      lastSenderId = mayaruId,
      speakers = List("马雅茹"),
      turns = List("马雅茹：气冷抖了"),
      isLatest = true,
      mentionsOrQuotesBot = false,
      hasQuestion = false,
      turnCount = 1,
      lastAtMs = now + 40_000L,
      messageIds = List(204L),
      senderIds = Set(mayaruId),
    )
    val ownPicked = ChatFallbackService.collectApprovedPhotoIds(
      List(ReplyBudgetEnforcer.ApprovedLine(mayaruLine, LineAction.Light)),
      hist,
    )
    ownPicked should contain allOf (201L, 202L)

    // 3. 鸭餐馆对刚发的图紧邻评一句「草」（不同线），也应把刚发的连图 201L/202L 带入视觉
    val duckLine = TopicLineGrouper.CandidateLine(
      id = "L1",
      lastMessageId = 203L,
      lastSenderId = duckId,
      speakers = List("欢迎来到鸭餐馆"),
      turns = List("欢迎来到鸭餐馆：草"),
      isLatest = false,
      mentionsOrQuotesBot = false,
      hasQuestion = false,
      turnCount = 1,
      lastAtMs = now + 38_000L,
      messageIds = List(203L),
      senderIds = Set(duckId),
    )
    val followupPicked = ChatFallbackService.collectApprovedPhotoIds(
      List(ReplyBudgetEnforcer.ApprovedLine(duckLine, LineAction.Light)),
      hist,
    )
    followupPicked should contain allOf (201L, 202L)
  }

  it should "ignore historical quoted photo slots when replyScoped is true" in {
    val histQuoteSlot = ChatCurrentImages.PhotoSlot(
      index = 3,
      speaker = "马雅茹",
      url = Some("https://x/hist-quote.jpg"),
      fileSize = None,
      messageId = 501L,
      senderId = -1L,
      isCurrent = false,
      isQuoted = true,
      isCurrentQuote = false,
    )
    val curQuoteSlot = ChatCurrentImages.PhotoSlot(
      index = 4,
      speaker = "达芬奇",
      url = Some("https://x/cur-quote.jpg"),
      fileSize = None,
      messageId = 502L,
      senderId = -1L,
      isCurrent = false,
      isQuoted = true,
      isCurrentQuote = true,
    )

    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 1001L,
      currentPlainText = "[引用]你：来打你啦\n@艾尔菲斯 打回去",
      slots = List(histQuoteSlot),
      historyNewestFirst = Nil,
    ) shouldBe Nil

    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 1001L,
      currentPlainText = "[引用]达芬奇：[图片]\n看看",
      slots = List(histQuoteSlot, curQuoteSlot),
      historyNewestFirst = Nil,
    ) shouldBe List(curQuoteSlot)
  }

  it should "select quoted image after expandForChat keeps image on quote line" in {
    val img = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    val expanded = o.lartifa.jam.onebot.cq.ReplyExpand.expandForChat(
      "[CQ:reply,id=9][CQ:at,qq=2104971390] mayaru 的学校厕所.jpg",
      id => if (id == 9L) Some(o.lartifa.jam.onebot.cq.ReplyExpand.formatQuote("对", img)) else None,
      id => if (id == 2104971390L) Some("对") else None,
    )
    val (_, slots) = ChatCurrentImages.redactExpandedAttributed(
      message = expanded,
      speaker = "喵君",
      startIndex = 1,
      messageId = 99L,
      senderId = 1001L,
      isCurrent = true,
    )
    slots should have size 1
    slots.head.speaker shouldBe "对"
    slots.head.isCurrentQuote shouldBe true

    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 1001L,
      currentPlainText = expanded,
      slots = slots,
      historyNewestFirst = Nil,
    ) shouldBe slots
  }
}
