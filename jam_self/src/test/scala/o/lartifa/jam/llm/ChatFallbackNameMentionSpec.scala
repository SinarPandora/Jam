package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.PrivateMessage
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

  "ChatFallbackService.startsWithCharacterName" should "trim leading spaces and require name at start" in {
    ChatFallbackService.startsWithCharacterName("艾尔菲斯，我的主人是谁", "艾尔菲斯") shouldBe true
    ChatFallbackService.startsWithCharacterName("  艾尔菲斯在吗", "艾尔菲斯") shouldBe true
    ChatFallbackService.startsWithCharacterName("你说艾尔菲斯会不会", "艾尔菲斯") shouldBe false
    ChatFallbackService.startsWithCharacterName("今天吃啥", "艾尔菲斯") shouldBe false
  }

  "ChatFallbackService.classifyImmediateTrigger" should "mark name-at-start as Direct" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("艾尔菲斯，我的主人是谁", selfId = 90001L)
    ChatFallbackService.classifyImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe
      ChatFallbackService.ImmediateKind.Direct
  }

  it should "mark mid-sentence bare name as NameOnly" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("你们觉得艾尔菲斯会做游戏吗", selfId = 90001L)
    ChatFallbackService.classifyImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe
      ChatFallbackService.ImmediateKind.NameOnly
  }

  it should "not treat @someone else + mid name as immediate" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("[CQ:at,qq=596973462] 你说艾尔菲斯会不会给你记小本本", selfId = 90001L)
    ChatFallbackService.classifyImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe
      ChatFallbackService.ImmediateKind.None
    ChatFallbackService.isImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe false
  }

  it should "keep Direct when both @bot and @someone else" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("[CQ:at,qq=90001][CQ:at,qq=596] 你看", selfId = 90001L)
    ChatFallbackService.classifyImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe
      ChatFallbackService.ImmediateKind.Direct
  }

  it should "mark @bot as Direct" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val ev = stubPrivate("[CQ:at,qq=90001] 在吗", selfId = 90001L)
    ChatFallbackService.classifyImmediateTrigger(ev, cfg, "艾尔菲斯") shouldBe
      ChatFallbackService.ImmediateKind.Direct
  }

  "ChatFallbackService.visionImageLines" should "keep history images when there is no reply quote" in {
    val lines = ChatFallbackService.visionImageLines(
      visionOn = true,
      replyScoped = false,
      currentSpeaker = "葱葱",
      currentText = "评价一下",
      history = Seq(
        ChatFallbackService.VisionImageLine("杯子", "[CQ:image,file=a.jpg,url=https://x/a.jpg]"),
        ChatFallbackService.VisionImageLine("习子", "入被炉"),
      ),
    )
    lines.map(l => l.speaker -> l.text) shouldBe List(
      "葱葱" -> "评价一下",
      "杯子" -> "[CQ:image,file=a.jpg,url=https://x/a.jpg]",
      "习子" -> "入被炉",
    )
  }

  it should "only use the current turn when the user quoted a message" in {
    ChatFallbackService.visionImageLines(
      visionOn = true,
      replyScoped = true,
      currentSpeaker = "葱葱",
      currentText = "[引用]花匠：梦到寿司\n评价一下",
      history = Seq(
        ChatFallbackService.VisionImageLine("杯子", "[CQ:image,file=a.jpg,url=https://x/a.jpg]"),
      ),
    ).map(_.text) shouldBe List("[引用]花匠：梦到寿司\n评价一下")
  }

  it should "return nothing when vision is off" in {
    ChatFallbackService.visionImageLines(
      visionOn = false,
      replyScoped = false,
      currentSpeaker = "葱葱",
      currentText = "你好",
      history = Seq(
        ChatFallbackService.VisionImageLine("杯子", "[CQ:image,file=a.jpg,url=https://x/a.jpg]"),
      ),
    ) shouldBe Nil
  }

  "ChatFallbackService.formatVisionAttribution" should "list speakers in image order" in {
    ChatFallbackService.formatVisionAttribution(Seq("杯子", "软泥")) shouldBe
      """附图归属（与下方图片顺序一致）：
        |1. 杯子发的图
        |2. 软泥发的图""".stripMargin
  }

  it should "return empty when no speaker is bound" in {
    ChatFallbackService.formatVisionAttribution(Seq("", "  ")) shouldBe ""
  }

  "ChatFallbackService.visionImageTexts" should "still expose plain text list for compatibility" in {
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

  it should "keep tiny multi bubbles when softJunkGuard is off" in {
    ChatFallbackService.formatPlainReply(
      "毛，毛，毛肚",
      maxChars = 60,
      splitInTwo = true,
      mergeProb = 0.0,
      softJunkGuard = false,
    ) shouldBe List("毛", "毛", "毛肚")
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

  "ChatFallbackService.formatPlainReply" should "allow more than 4 lines when maxLines is relaxed for recap" in {
    val raw = (1 to 6).map(i => s"第${i}件事：大家聊了一会儿话题$i").mkString("\n")
    val defaultCut = ChatFallbackService.formatPlainReply(raw, maxChars = 450, splitInTwo = false)
    defaultCut.mkString("\n") should not include "第5件事"

    val recapKeep = ChatFallbackService.formatPlainReply(raw, maxChars = 450, splitInTwo = false, maxLines = 12)
    recapKeep.mkString("\n") should include("第6件事")
  }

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

  it should "mark quote-bot messages as Direct and leave quote-other or free questions as None" in {
    val cfg = stubCfg(immediateOnAt = true, immediateOnPrivate = false)
    val botQuote = MessageRecord(
      id = 1L,
      message = "昨晚没睡好",
      messageId = 777L,
      messageType = "group",
      postType = "message",
      senderId = 90001L,
      selfId = 90001L,
      timestamp = java.time.LocalDateTime.now(),
    )
    val otherQuote = botQuote.copy(messageId = 778L, senderId = 55555L, message = "艾尔菲斯怎么看")

    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("[CQ:reply,id=777] 真假", selfId = 90001L),
      cfg,
      "艾尔菲斯",
      Seq(botQuote),
    ) shouldBe ChatFallbackService.ImmediateKind.Direct

    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("[CQ:reply,id=778] 你说得对", selfId = 90001L),
      cfg,
      "艾尔菲斯",
      Seq(otherQuote),
    ) shouldBe ChatFallbackService.ImmediateKind.None

    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("[CQ:reply,id=777][CQ:at,qq=55555] 你看她说啥", selfId = 90001L),
      cfg,
      "艾尔菲斯",
      Seq(botQuote),
    ) shouldBe ChatFallbackService.ImmediateKind.None

    ChatFallbackService.classifyImmediateTrigger(
      stubPrivate("今天中午吃啥？为什么没人说话？", selfId = 90001L),
      cfg,
      "艾尔菲斯",
      Nil,
    ) shouldBe ChatFallbackService.ImmediateKind.None
  }

  private def stubPrivate(text: String, selfId: Long): PrivateMessage = {
    import o.lartifa.jam.common.util.GlobalConstant.MessageType
    import o.lartifa.jam.onebot.domain.SenderInfo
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
