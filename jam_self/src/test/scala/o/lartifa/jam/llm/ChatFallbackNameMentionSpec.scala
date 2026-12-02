package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ChatFallbackNameMentionSpec extends AnyFlatSpec with Matchers {

  "ChatFallbackService.mentionsCharacterName" should "hit when message contains character name" in {
    ChatFallbackService.mentionsCharacterName("艾尔菲斯你看这个", "艾尔菲斯") shouldBe true
    ChatFallbackService.mentionsCharacterName("嘿，果酱", "果酱") shouldBe true
  }

  it should "miss when name absent or blank" in {
    ChatFallbackService.mentionsCharacterName("今天吃啥", "艾尔菲斯") shouldBe false
    ChatFallbackService.mentionsCharacterName("艾尔菲斯", "") shouldBe false
    ChatFallbackService.mentionsCharacterName("艾尔菲斯", "   ") shouldBe false
    ChatFallbackService.mentionsCharacterName(null, "果酱") shouldBe false
  }

  "ChatFallbackService.isImmediateTrigger" should "treat CQ at as immediate when immediate_on_at" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("[CQ:at,qq=90001] 在吗", selfId = 90001L)
    ChatFallbackService.isImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe true
  }

  it should "treat character name as immediate when immediate_on_at" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("艾尔菲斯你看", selfId = 90001L)
    ChatFallbackService.isImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe true
  }

  it should "not treat plain group-like text as immediate without at/name" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    // PrivateMessage + immediateOnPrivate=false：仅测 at/name 分支
    val ev = stubPrivate("今天吃啥", selfId = 90001L)
    ChatFallbackService.isImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe false
  }

  "ChatFallbackService.isAtOrNameMention" should "hit on CQ at or character name when immediate_on_at" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    ChatFallbackService.isAtOrNameMention(
      stubPrivate("[CQ:at,qq=90001] 惹啊啊", selfId = 90001L),
      cfg,
      "艾尔菲斯",
    ) shouldBe true
    ChatFallbackService.isAtOrNameMention(
      stubPrivate("艾尔菲斯", selfId = 90001L),
      cfg,
      "艾尔菲斯",
    ) shouldBe true
    ChatFallbackService.isAtOrNameMention(
      stubPrivate("今天吃啥", selfId = 90001L),
      cfg,
      "艾尔菲斯",
    ) shouldBe false
  }

  it should "miss when immediate_on_at is off" in {
    val cfg = stubCfg(immediateOnAt = false, immediateOnPrivate = false)
    ChatFallbackService.isAtOrNameMention(
      stubPrivate("[CQ:at,qq=90001] 在吗", selfId = 90001L),
      cfg,
      "艾尔菲斯",
    ) shouldBe false
  }

  "ChatFallbackService.visionImageTexts" should "keep history images when there is no reply quote" in {
    ChatFallbackService.visionImageTexts(
      visionOn = true,
      replyScoped = false,
      currentText = "评价一下",
      historyMessages = Seq("[CQ:image,file=a.jpg,url=https://x/a.jpg]", "入被炉"),
    ) shouldBe List(
      "评价一下",
      "[CQ:image,file=a.jpg,url=https://x/a.jpg]",
      "入被炉",
    )
  }

  it should "only use the current turn when the user quoted a message" in {
    ChatFallbackService.visionImageTexts(
      visionOn = true,
      replyScoped = true,
      currentText = "[引用]花匠：梦到寿司\n评价一下",
      historyMessages = Seq("[CQ:image,file=a.jpg,url=https://x/a.jpg]", "入被炉"),
    ) shouldBe List("[引用]花匠：梦到寿司\n评价一下")
  }

  it should "drop history images when @/叫名 senderFocus even if the yell has no image" in {
    ChatFallbackService.visionImageTexts(
      visionOn = true,
      replyScoped = false,
      currentText = "[CQ:at,qq=90001] 惹啊啊",
      historyMessages = Seq(
        "[CQ:image,file=bird.jpg,url=https://x/bird.jpg]",
        "[CQ:image,file=gap.jpg,url=https://x/gap.jpg]",
        "嘎嘎",
      ),
      senderFocus = true,
    ) shouldBe List("[CQ:at,qq=90001] 惹啊啊")
  }

  it should "return nothing when vision is off" in {
    ChatFallbackService.visionImageTexts(
      visionOn = false,
      replyScoped = false,
      currentText = "你好",
      historyMessages = Seq("[CQ:image,file=a.jpg,url=https://x/a.jpg]"),
    ) shouldBe Nil
  }

  "ChatFallbackService.formatPlainReply" should "clip to maxChars, split with breathing, and strip trailing punctuation" in {
    ChatFallbackService.formatPlainReply(
      "今天天气真不错！不过我还是想在家里摸鱼。",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
    ) shouldBe List("今天天气真不错", "不过我还是想在家里摸鱼")

    ChatFallbackService.formatPlainReply(
      "香菜啊，还行，不讨厌也不至于专门去夹。",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
    ) shouldBe List("香菜啊", "还行", "不讨厌也不至于专门去夹")

    ChatFallbackService.formatPlainReply(
      "今天天气真不错！不过我还是想在家里摸鱼。",
      maxChars = 60,
      splitInTwo = false,
    ) shouldBe List("今天天气真不错！不过我还是想在家里摸鱼")

    val long = "第一句已经说完。第二句稍微凑一点字数好触发六十字符的上限限制然后看看会不会顺利截断成前面那句。"
    val out = ChatFallbackService.formatPlainReply(long, maxChars = 60, splitInTwo = true, mergeProb = 0.0)
    out.map(_.length).sum should be <= 60
    out.last should not endWith "。"
  }

  "ChatFallbackService.DeepThinkUserHint" should "keep persona-style constraints instead of unlocking essays" in {
    val h = ChatFallbackService.DeepThinkUserHint
    h should include("心里认真想")
    h should include("短、口语")
    h should include("不要写成说明文")
    h should not include "不受平时简短限制"
    h should not include "展开把理由和要点说透"
  }

  "ChatFallbackService.formatPlainReply" should "replace 毛肚-style tiny multi bubbles with soft fallback" in {
    ChatFallbackService.formatPlainReply(
      "毛，毛，毛肚",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
    ) shouldBe List(ReplyBubbles.SoftJunkFallback)

    ChatFallbackService.formatPlainReply(
      "？",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
    ) shouldBe List("？")
  }

  "ChatFallbackService.formatDeepThinkReply" should "strip thinking then apply plain reply caps" in {
    val essay =
      "<think>长篇推理不要发出去</think>" +
        "披萨那玩意儿就别当我的锚点了，那是雷区不是命根子。" +
        "至于蓝色大肥鱼听着像某种服务器机房里的吉祥物，我就是我跟哪个模型关系不大。"
    val out =
      ChatFallbackService.formatDeepThinkReply(essay, maxChars = 30, splitInTwo = true, mergeProb = 0.0)
    out.mkString should not include "think"
    out.mkString should not include "蓝色大肥鱼"
    out.map(_.length).sum should be <= 30
  }

  private def stubCfg(immediateOnAt: Boolean, immediateOnPrivate: Boolean): LlmChatConfig =
    LlmChatConfig(
      enabled = true,
      baseUrl = "http://localhost",
      apiKey = "x",
      model = "m",
      persona = "p",
      contextSize = 8,
      temperature = 0.5,
      timeoutMs = 1000,
      maxTokens = 64,
      debounceMs = 0,
      replyFrequency = 30,
      immediateOnAt = immediateOnAt,
      immediateOnPrivate = immediateOnPrivate,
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
       eventMemoryInjectLimit = 4,
      autoDream = false,
      dreamContextSize = 12,
      memoryEngine = "mai_bot",
    )

  private def stubPrivate(text: String, selfId: Long): o.lartifa.jam.onebot.domain.PrivateMessage = {
    import o.lartifa.jam.common.util.GlobalConstant.MessageType
    import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
    import o.lartifa.jam.onebot.protocol.api.OutboundGateway
    val noop = new OutboundGateway {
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
      outbound = noop,
    )
  }
}
