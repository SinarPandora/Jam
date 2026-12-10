package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

/**
 * 搬家前冻结：钉住 ChatFallbackService companion 里即将外移的纯工具结果。
 * 调用仍走 ChatFallbackService.* 转发，搬家后必须仍绿。
 */
class ChatFallbackCompanionFreezeSpec extends AnyFlatSpec with Matchers {

  private def noopOutbound: OutboundGateway = new OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean = false): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String = ""): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String = "",
    ): Unit = ()
  }

  private def stubPrivate(text: String, selfId: Long = 90001L): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = MessageType.PRIVATE,
      messageId = 1L,
      senderId = 2L,
      selfId = selfId,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_FRIEND),
      sender = SenderInfo(2L),
      outbound = noopOutbound,
    )

  private def stubCfg(immediateOnAt: Boolean, immediateOnPrivate: Boolean): LLMChatConfig =
    LLMChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      maxTokensRich = 320,
      debounceMs = 0,
      replyFrequency = 30,
      immediateOnAt = immediateOnAt,
      immediateOnPrivate = immediateOnPrivate,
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
    )

  "triggers" should "freeze name / ImmediateKind / quote-bot classification" in {
    ChatFallbackService.mentionsCharacterName("艾尔菲斯你看", "艾尔菲斯") shouldBe true
    ChatFallbackService.mentionsCharacterName("今天吃啥", "艾尔菲斯") shouldBe false
    ChatFallbackService.startsWithCharacterName("  艾尔菲斯在吗", "艾尔菲斯") shouldBe true
    ChatFallbackService.startsWithCharacterName("你说艾尔菲斯", "艾尔菲斯") shouldBe false

    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("艾尔菲斯，主人是谁"),
      cfg,
      "艾尔菲斯",
    ) shouldBe ChatFallbackService.ImmediateKind.Direct
    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("你们觉得艾尔菲斯会做游戏吗"),
      cfg,
      "艾尔菲斯",
    ) shouldBe ChatFallbackService.ImmediateKind.NameOnly
    ChatFallbackService.isImmediateTrigger(stubPrivate("今天吃啥"), cfg, "艾尔菲斯") shouldBe false

    ChatFallbackService.isQuoteBotMessage(
      "[CQ:reply,id=9] 嗯",
      selfId = 90001L,
      quotedRecords = Seq(
        MessageRecord(
          id = 1L,
          message = "我刚说的",
          messageId = 9L,
          senderId = 90001L,
          selfId = 90001L,
          timestamp = LocalDateTime.now(),
        ),
      ),
    ) shouldBe true
  }

  "format/token" should "freeze plain/deep-think reply shaping and token budget" in {
    ChatFallbackService.formatPlainReply(
      "今天天气真不错！不过我还是想在家里摸鱼。",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
    ) shouldBe List("今天天气真不错", "不过我还是想在家里摸鱼")

    val essay =
      "<think>长篇推理不要发出去</think>披萨那玩意儿就别当我的锚点了。"
    val deep =
      ChatFallbackService.formatDeepThinkReply(essay, maxChars = 30, splitInTwo = false, mergeProb = 0.0)
    deep.mkString should not include "think"
    deep.map(_.length).sum should be <= 30

    ChatFallbackService.formatInlinePersonaFacts("# 标题\n\n事实一\n【小节】\n事实二") shouldBe
      "- 事实一\n- 事实二"

    val c = stubCfg(immediateOnAt = true, immediateOnPrivate = true)
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = false) shouldBe 64
    ChatFallbackService.tokenBudget(c, rich = true, webSearch = false) shouldBe 320
    ChatFallbackService.tokenBudget(c, rich = false, webSearch = true) shouldBe 320
  }

  "sender lookup" should "freeze preferred-name resolver over history" in {
    val hist = Seq(
      MessageRecord(
        id = 1L,
        message = "hi",
        messageId = 1L,
        senderId = 42L,
        senderName = "群名片",
        selfId = 9L,
        timestamp = LocalDateTime.now(),
      ),
    )
    val nameOf = ChatFallbackService.senderNameResolver(
      hist,
      selfId = 9L,
      characterName = "果酱",
      preferredNamesByQQ = Map(42L -> "习子"),
    )
    nameOf(42L) shouldBe Some("习子")
    nameOf(9L) shouldBe Some("果酱")
  }

  "vision" should "freeze slot selection, followup cue, and attribution text" in {
    ChatFallbackService.looksLikeImageFollowup("评价一下") shouldBe true
    ChatFallbackService.looksLikeImageFollowup("草") shouldBe true
    ChatFallbackService.looksLikeImageFollowup("我要鲨了你我在上班") shouldBe false
    ChatFallbackService.stripTurnSpeakerPrefix("欢迎来到鸭餐馆：草") shouldBe "草"

    ChatFallbackService.visionImageLines(
      visionOn = true,
      replyScoped = false,
      currentSpeaker = "葱葱",
      currentText = "评价一下",
      history = Seq(
        ChatFallbackService.VisionImageLine("杯子", "[CQ:image,file=a.jpg,url=https://x/a.jpg]"),
      ),
    ).map(l => l.speaker -> l.text) shouldBe List(
      "葱葱" -> "评价一下",
      "杯子" -> "[CQ:image,file=a.jpg,url=https://x/a.jpg]",
    )

    ChatFallbackService.formatVisionAttribution(Seq("杯子", "软泥")) shouldBe
      """附图归属（与下方图片顺序一致）：
        |1. 杯子发的图
        |2. 软泥发的图""".stripMargin

    val labeled = ChatFallbackService.toLabeledImages(
      List(
        ChatCurrentImages.VisionImage(
          dataUrl = "data:image/png;base64,xx",
          mime = "image/png",
          bytes = 2,
          side = 1,
          speaker = "杯子",
          slotIndex = 1,
        ),
      ),
    )
    labeled.head.label should include("附图#1")
    labeled.head.label should include("杯子")
  }
}
