package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.testing.TestSupport
import o.lartifa.jam.llm.ReplyBudgetEnforcer.LineAction
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.llm.gate.{Engage, GateDecision, ReplyGate}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}

class ChatVisionSelectSpec extends AnyFlatSpec with Matchers {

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

  "selectVisionSlots" should "pick the same sender's recent photo when a quote has no image" in {
    val own = ChatCurrentImages.PhotoSlot(
      index = 8,
      speaker = "花匠",
      url = Some("https://x/monitor.jpg"),
      fileSize = None,
      messageId = 801L,
      senderId = 393061502L,
    )
    val other = ChatCurrentImages.PhotoSlot(
      index = 7,
      speaker = "路西法",
      url = Some("https://x/other.jpg"),
      fileSize = None,
      messageId = 701L,
      senderId = 1321823505L,
    )
    val now = 1_765_000_000_000L
    val hist = Seq(
      rec(2L, "[CQ:reply,id=1][CQ:at,qq=852619455]", 802L, 393061502L, "花匠", now + 2000L),
      rec(1L, "[CQ:image,file=monitor.jpg,sub_type=0,url=https://x/monitor.jpg]", 801L, 393061502L, "花匠", now),
    )
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 393061502L,
      currentPlainText = "[引用]软泥：是鸟吗\n@软泥",
      slots = List(other, own),
      historyNewestFirst = hist,
    ) shouldBe List(own)
  }

  it should "not pick someone else's nearby photo on a quote with no image" in {
    val other = ChatCurrentImages.PhotoSlot(
      index = 7,
      speaker = "路西法",
      url = Some("https://x/other.jpg"),
      fileSize = None,
      messageId = 701L,
      senderId = 1321823505L,
    )
    val now = 1_765_000_000_000L
    val hist = Seq(
      rec(2L, "[CQ:reply,id=1]", 802L, 393061502L, "花匠", now + 2000L),
      rec(1L, "[CQ:image,file=other.jpg,sub_type=0,url=https://x/other.jpg]", 701L, 1321823505L, "路西法", now),
    )
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 393061502L,
      currentPlainText = "[引用]软泥：是鸟吗",
      slots = List(other),
      historyNewestFirst = hist,
    ) shouldBe Nil
  }

  it should "keep current image CQ intact when dialogue uses the original message" in {
    val original =
      "[CQ:image,file=23317772E222297BF639BB9276BEF4CC.png,sub_type=0,url=https://multimedia.nt.qq.com.cn/download?appid=1407&fileid=EhSWntQ2xDDfpyMrVfJ72ZRNufdDkBiwsywg]"
    original.length should be > 90
    val clipped = original.take(90) + "…"
    ChatCurrentImages.containsNormalPhoto(clipped) shouldBe false
    ChatCurrentImages.containsNormalPhoto(original) shouldBe true
    val (_, slots) = ChatCurrentImages.redactCqImagesAttributed(
      original,
      speaker = "路西法",
      startIndex = 1,
      messageId = 1582584132L,
      senderId = 1321823505L,
      isCurrent = true,
    )
    slots.map(_.fileKey) shouldBe List(Some("23317772E222297BF639BB9276BEF4CC.png"))
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = false,
      currentSenderId = 1321823505L,
      currentPlainText = "[图片]",
      slots = slots,
      historyNewestFirst = Nil,
    ) shouldBe slots
  }

  "decideInterjection" should "use expanded original as Multi turnText, not the 90-char summary" in {
    val original =
      "[CQ:image,file=23317772E222297BF639BB9276BEF4CC.png,sub_type=0,url=https://multimedia.nt.qq.com.cn/download?appid=1407&fileid=EhSWntQ2xDDfpyMrVfJ72ZRNufdDkBiwsywg]"
    original.length should be > 90
    val event = groupMsg(7L, original)
    val clipped = original.take(90) + "…"
    val line = TopicLineGrouper.CandidateLine(
      id = "L1",
      lastMessageId = 7L,
      lastSenderId = 10L,
      speakers = List("路西法"),
      turns = List(s"路西法：$clipped"),
      isLatest = true,
      mentionsOrQuotesBot = false,
      hasQuestion = false,
      turnCount = 1,
      lastAtMs = 1L,
    )
    val pending = Vector(
      InterjectionWindow.PendingEntry(
        messageId = 7L,
        senderId = 10L,
        senderName = "路西法",
        rawText = original,
        expandedText = original,
        timestampMs = 1L,
        event = event,
      ),
    )
    val cfg = LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "sk-test",
      model = "m",
      persona = "测",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 5000,
      maxTokens = 64,
      debounceMs = 0,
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
      echoFollowEnabled = false,
      interjectionBudgetEnabled = true,
    )
    val module = new ReplyDecisionModule(
      replyGate = () => new AlwaysEngage,
      replyJudge = (_, _, _, _, _) => ZIO.succeed(Verdict.Skip),
      echoFollowJudge = (_, _, _) => ZIO.succeed(GroupEchoFollow.Verdict.Skip),
      replyLinesJudge = (_, candidates, _, _, _) =>
        ZIO.succeed(candidates.map(_.id -> LineAction.Deep(think = false)).toMap),
      memoryEngine = () => new EmptyMemory,
      recentHistory = (_, _) => ZIO.succeed(Nil),
      thinkEnabled = () => false,
      client = new OpenAiChatClient(() => cfg) {
        override def complete(
          system: String,
          user: String,
          maxTokensOverride: Option[Int],
          webSearch: Boolean,
          images: List[String],
          imageDetail: String,
          reflect: Boolean,
          deepThink: Boolean,
        ): Task[String] = ZIO.succeed("stub")
      },
      cfg = () => cfg,
      buildCandidateLines = (_, _, _, _) => ZIO.succeed(List(line)),
      asideHint = (_, _, _) => ZIO.succeed(""),
      usesDefaultReplyJudge = false,
      usesDefaultReplyLinesJudge = false,
      topicShiftSilence = TestSupport.runZio(o.lartifa.jam.llm.gate.TopicShiftSilence.make),
      nameShutMute = TestSupport.runZio(o.lartifa.jam.llm.gate.NameShutMute.make),
      busyHours = o.lartifa.jam.llm.gate.BusyHoursTestSupport.unsetRuntime,
    )
    val outcome = TestSupport.runZio(
      module.decideInterjection(event, ChatInfo(event), cfg, pending = pending, skipGate = false),
    )
    outcome.decision match {
      case ReplyDecision.Multi(_, turnText, false, _) =>
        turnText shouldBe original
        line.summaryLine should include("…")
      case other => fail(s"unexpected $other")
    }
  }

  private def groupMsg(id: Long, text: String): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = "group",
      messageId = id,
      senderId = 10L,
      selfId = 9L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = None,
      groupId = 9601L,
      sender = SenderInfo(10L),
      outbound = new OutboundGateway {
        def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = 1L
        def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = 2L
        def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
        def setGroupAddRequest(flag: String, requestType: String, approve: Boolean, reason: String): Unit = ()
      },
    )

  private class EmptyMemory extends MemoryEngine {
    def dialogueContextSize: Int = 6
    def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
      ZIO.succeed(MemoryPromptBits())
    def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] =
      ZIO.unit
  }

  private class AlwaysEngage extends ReplyGate {
    def decide(event: ChatMessage, chat: ChatInfo, nowMs: Long): Task[GateDecision] =
      ZIO.succeed(Engage)
    def recordSpoke(chat: ChatInfo, nowMs: Long, repliedTo: Long): Task[Unit] = ZIO.unit
    def lastReplied(chat: ChatInfo): Task[(Long, Long)] = ZIO.succeed((0L, 0L))
    def noteHumanMessage(chat: ChatInfo): Task[Unit] = ZIO.unit
    def humanSilence(chat: ChatInfo): Task[(Int, Boolean)] = ZIO.succeed((2, true))
    def lullAlreadySpoken(chat: ChatInfo): Task[Boolean] = ZIO.succeed(false)
    def markLullSpoken(chat: ChatInfo): Task[Unit] = ZIO.unit
  }
}
