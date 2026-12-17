package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.domain.{PrivateMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class ChatPromptBuilderSpec extends AnyFlatSpec with Matchers {

  private val noopOutbound: OutboundGateway = new OutboundGateway {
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

  private def record(
    id: Long,
    sender: Long,
    text: String,
    senderName: String = "",
    messageId: Long = -2L,
    postType: String = "message",
  ): MessageRecord =
    MessageRecord(
      id = id,
      message = text,
      messageId = if (messageId == -2L) id else messageId,
      messageType = MessageType.PRIVATE,
      postType = postType,
      senderId = sender,
      selfId = 90001L,
      senderName = senderName,
      timestamp = LocalDateTime.now(),
    )

  private def current(text: String, nickname: Option[String] = None): PrivateMessage =
    PrivateMessage(
      postType = "message",
      messageType = MessageType.PRIVATE,
      messageId = 99L,
      senderId = 10001L,
      selfId = 90001L,
      time = 1L,
      message = text,
      rawMessage = text,
      font = 0L,
      subType = Some(MessageType.SUB_TYPE_FRIEND),
      sender = SenderInfo(10001L, nickname = nickname),
      outbound = noopOutbound,
    )

  "ChatPromptBuilder" should "mark bot lines as 你 and inject person note" in {
    val history = Seq(
      record(2, 90001L, "嗨"),
      record(1, 10001L, "在吗"),
    )
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = history,
      current = current("吃了吗"),
      botSelfId = 90001L,
      personNote = Some("喜欢猫"),
      expressionHabits = "在「打招呼」时可以说成「哈喽呀」",
      jargonHints = "绝绝子：特别好",
    )
    built.system should include("人设A")
    built.system should include("喜欢猫")
    built.system should include("哈喽呀")
    built.system should include("绝绝子")
    built.system should include("别长篇大论")
    built.system should include("不要重复你刚刚说过的那一句")
    built.system should not include "可以搜索"
    built.system should not include "这个会话里你还记得这些事"
    built.system should include("分清谁说了什么")
    built.user should include("每行都是「谁：说了什么」")
    built.user should include("你：嗨")
    built.user should include("用户10001：在吗")
    built.user should include("用户10001：吃了吗")
    built.user should include("现在，你说：")
    built.user should include("现在是：")
    built.user should not include "对方刚说："
  }

  it should "put stable rules before variable memory in system (DeepSeek prefix cache)" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("吃了吗"),
      botSelfId = 90001L,
      personNote = Some("喜欢猫"),
      expressionHabits = "在「打招呼」时可以说成「哈喽呀」",
      replyRules = "- 用日常口语回复\n- 只输出你要说的话",
    )
    val sys = built.system
    val rulesAt = sys.indexOf("规则：")
    val noteAt = sys.indexOf("喜欢猫")
    val exprAt = sys.indexOf("哈喽呀")
    rulesAt should be >= 0
    noteAt should be > rulesAt
    exprAt should be > rulesAt
  }

  it should "put a fixed clock hint after dialogue in the user prompt" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("几点了"),
      botSelfId = 90001L,
      clockHint = "现在是：2026年12月1日 17:03",
    )
    built.user.linesIterator.next() shouldBe "下面是最近的聊天（每行都是「谁：说了什么」）："
    val lines = built.user.linesIterator.toList
    val clockIdx = lines.indexWhere(_.contains("现在是：2026年12月1日 17:03"))
    val sayIdx = lines.indexWhere(_.contains("现在，你说："))
    clockIdx should be >= 0
    sayIdx should be > clockIdx
  }

  it should "prefer sender display name and drop placeholders" in {
    val history = Seq(
      record(4, 90001L, "不会用那个啦", messageId = 0L),
      record(3, 90001L, "LLM闲聊兜底 deadbeef", messageId = -1L, postType = "placeholder"),
      record(2, 10001L, "在吗", senderName = "喵君"),
      record(1, 10002L, "路过", senderName = "  "),
    )
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = history,
      current = current("吃了吗"),
      botSelfId = 90001L,
    )
    built.user should include("喵君：在吗")
    built.user should include("用户10002：路过")
    built.user should include("你：不会用那个啦")
    built.user should not include "LLM闲聊兜底"
    built.user should not include "deadbeef"
  }

  it should "prefer social preferred_name over group-card sender_name for speaker labels" in {
    val xizi = 814664044L
    val history = Seq(
      record(1, xizi, "不都是艾尔菲斯被整了吗", senderName = "神父今天填坑了吗"),
    )
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = history,
      current = current("她天天造谣", nickname = Some("神父今天填坑了吗")).copy(
        senderId = xizi,
        sender = SenderInfo(xizi, nickname = Some("神父今天填坑了吗"), card = Some("神父今天填坑了吗")),
      ),
      botSelfId = 90001L,
      preferredNamesByQQ = Map(xizi -> "习子"),
    )
    built.user should include("习子：不都是艾尔菲斯被整了吗")
    built.user should include("习子：她天天造谣")
    built.user should not include "神父今天填坑了吗"
    ChatPromptBuilder.speakerLabel(
      senderId = xizi,
      botSelfId = 90001L,
      displayName = "神父今天填坑了吗",
      preferredName = "习子",
    ) shouldBe "习子"
  }

  it should "remind the model that group card is not the person's name" in {
    ChatPromptBuilder.DefaultRules should include("群名片长什么样不等于对方是谁")
  }

  it should "forbid naming an image sender without dialogue or attribution evidence" in {
    ChatPromptBuilder.DefaultRules should include("没在对话行或附图归属里看到某人发出该图/该梗，就不要说是谁发的")
    ChatPromptBuilder.DefaultRules should include("动作对准引起这件事的人或对方指明的对象")
  }

  it should "route bot logic/reply complaints to soothing instead of banter" in {
    ChatPromptBuilder.DefaultRules should include("群友吐槽你的逻辑、记忆、回复或功能（哪怕带着玩笑口吻）时，先接情绪、小声认或顺台阶下，不顶嘴不辩解")
    ChatPromptBuilder.DefaultRules should include("吐槽第三人、游戏或日常时才陪着吐槽")
  }

  "ChatFallbackService.senderNameResolver" should "prefer preferred_name over history sender_name" in {
    val xizi = 814664044L
    val history = Seq(record(1, xizi, "嗨", senderName = "神父今天填坑了吗"))
    val nameOf = ChatFallbackService.senderNameResolver(
      history,
      selfId = 90001L,
      characterName = "艾尔菲斯",
      preferredNamesByQQ = Map(xizi -> "习子"),
    )
    nameOf(xizi) shouldBe Some("习子")
    nameOf(90001L) shouldBe Some("艾尔菲斯")
  }

  it should "inject event memory block when provided" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("还记得吗"),
      botSelfId = 90001L,
      eventMemory = "1. 约周五吃饭",
    )
    built.system should include("不要原样再说")
    built.system should include("约周五吃饭")
  }

  it should "use eventHeaderOverride for recap prompts" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("总结一下今天中午"),
      botSelfId = 90001L,
      eventMemory = "1. 中午聊了绝区零",
      eventHeaderOverride = Some("本群今天中午的话题记录（请直接概括）："),
      recapMode = true,
    )
    built.system should include("本群今天中午的话题记录")
    built.system should include("中午聊了绝区零")
    built.system should include("不必强行压成一句")
    built.system should not include "不要原样再说"
  }

  it should "inject persona facts as silent background when provided" in {
    val built = ChatPromptBuilder.build(
      persona = "你是艾尔菲斯，群里的群友。",
      history = Nil,
      current = current("中午吃什么"),
      botSelfId = 90001L,
      personaFacts = "- 喜欢酱香饼",
    )
    built.system should include("角色设定细节")
    built.system should include("没聊到不要主动提")
    built.system should include("喜欢酱香饼")
  }

  it should "omit persona facts block when empty" in {
    val built = ChatPromptBuilder.build(
      persona = "你是艾尔菲斯，群里的群友。",
      history = Nil,
      current = current("中午吃什么"),
      botSelfId = 90001L,
    )
    built.system should not include "角色设定细节（仅作静默背景参考，没聊到不要主动提）"
    built.system should not include "喜欢酱香饼"
  }

  it should "mention short search answers when webSearch is on" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("今天天气"),
      botSelfId = 90001L,
      webSearch = true,
    )
    built.system should include("可以搜索")
    built.system should include("不要贴长链接")
  }

  it should "mention vision rule and allow text override when vision is on" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("[CQ:image,file=a.jpg,url=https://x/a.jpg]看看"),
      botSelfId = 90001L,
      vision = true,
      currentTextOverride = Some("[图片]看看"),
    )
    built.system should include("附带的图片请结合对方在说的事短评")
    built.system should include("附图归属写了谁发的，没写到的人不要当成发图人")
    built.user should include("用户10001：[图片]看看")
    built.user should not include "CQ:image"
  }

  it should "label the current turn with the sender display name" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Seq(
        record(2, 10002L, "那就去北山吧", senderName = "大菜狗"),
        record(1, 90001L, "东山吧"),
      ),
      current = current("北山怎么样", nickname = Some("暗黑大局")),
      botSelfId = 90001L,
    )
    built.user should include("大菜狗：那就去北山吧")
    built.user should include("暗黑大局：北山怎么样")
    built.user should not include "对方刚说"
  }

  it should "redact image cq in history when asked" in {
    val image =
      "[CQ:image,summary=[动画表情],file=a.png,url=https://example.com/a.png]"
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Seq(record(1L, 10002L, image, senderName = "阿花")),
      current = current("剑来"),
      botSelfId = 90001L,
      redactHistoryImages = true,
    )
    built.user should include("阿花：[表情]")
    built.user should not include "CQ:image"
    built.user should not include "example.com"
  }

  it should "inject SXDL reference and rewrite rule" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("早"),
      botSelfId = 90001L,
      sxdlReference = "早上好呀～",
    )
    built.system should include("脚本参考")
    built.system should include("早上好呀～")
    built.system should include("不要照抄")
  }

  it should "keep group context but drop persona style when using ask rules" in {
    val built = ChatPromptBuilder.build(
      persona = ChatPromptBuilder.AskPersona,
      history = Seq(record(1, 10002L, "那事我记得", senderName = "真葱")),
      current = current("酱香饼是什么梗"),
      botSelfId = 90001L,
      personNote = Some("爱吃酱香饼"),
      eventMemory = "1. 聊过酱香饼",
      jargonHints = "酱香饼：群梗",
      netSenseMemory = Some("酱香饼 ≈ 群内老梗"),
      personaFacts = "",
      expressionHabits = "",
      preferenceMemory = None,
      replyRules = ChatPromptBuilder.AskRules,
    )
    built.system should include("普通问答助手")
    built.system should include("按当前问题直接回答")
    built.system should include("不要模仿那些回避")
    built.system should include("爱吃酱香饼")
    built.system should include("聊过酱香饼")
    built.system should include("群内老梗")
    built.system should not include "角色设定细节"
    built.system should not include "你可以参考这些说话习惯"
    built.system should not include "个人偏好"
    built.system should not include "用日常口语回复"
  }

  "ChatPromptBuilder.stripAskSelfPersona" should "drop self-persona lines but keep peer facts" in {
    val raw =
      """当前说话人：真葱（熟人）
        |关于你自己（群聊新记下的关系/外号/经历，不覆盖常驻人设）：群友偶尔会叫你：花匠；不爱被点名
        |在场/刚提到的人：
        |- 大菜狗""".stripMargin
    val cleaned = ChatPromptBuilder.stripAskSelfPersona(raw)
    cleaned should include("真葱")
    cleaned should include("大菜狗")
    cleaned should not include "关于你自己"
    cleaned should not include "常驻人设"
    cleaned should not include "群友偶尔会叫你"
  }

  it should "frame person note and event memory as quiet background and allow custom replyRules" in {
    val defaultBuilt = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("在干嘛"),
      botSelfId = 90001L,
      personNote = Some("喜欢猫"),
      eventMemory = "1. 聊过天气",
    )
    defaultBuilt.system should include("静默背景参考")
    defaultBuilt.system should include("不要主动翻旧账")
    defaultBuilt.system should include("优先跟着当前「最近的聊天」整体话题接话")
    defaultBuilt.system should include("不要把已经翻篇话题里的词硬塞进当前无关的话")
    defaultBuilt.system should include("不要再回头补答或换个说法重答")

    val customBuilt = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("在干嘛"),
      botSelfId = 90001L,
      replyRules = "- 只用两个字回复",
    )
    customBuilt.system should include("只用两个字回复")
    customBuilt.system should not include "优先跟着当前「最近的聊天」"
  }

  "ChatPromptBuilder.collapseConsecutiveBotTurns" should "merge adjacent bot bubbles within 60s in chronological order" in {
    val t0 = LocalDateTime.of(2026, 12, 5, 17, 6, 55)
    val historyNewestFirst = Seq(
      record(4L, 90001L, "这个我熟得很", messageId = 104L).copy(timestamp = t0.plusSeconds(4)),
      record(3L, 90001L, "我投我投", messageId = 103L).copy(timestamp = t0.plusSeconds(2)),
      record(2L, 90001L, "投资酱香饼", messageId = 102L).copy(timestamp = t0),
      record(1L, 10001L, "艾尔菲斯投资一下酱香饼", senderName = "真葱", messageId = 101L).copy(
        timestamp = t0.minusSeconds(6),
      ),
    )
    val collapsed = ChatPromptBuilder.collapseConsecutiveBotTurns(historyNewestFirst, botSelfId = 90001L)
    collapsed.size shouldBe 2
    collapsed.head.message shouldBe "投资酱香饼 / 我投我投 / 这个我熟得很"
    collapsed(1).message shouldBe "艾尔菲斯投资一下酱香饼"
  }

  it should "replace single-topic rule cleanly in multiLineMode and build approved line instruction" in {
    import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
    val l1 = TopicLineGrouper.CandidateLine("L1", 10L, 1L, List("甲"), List("甲：昨晚加班"), false, false, false, 1, 1L)
    val l2 = TopicLineGrouper.CandidateLine("L2", 20L, 2L, List("乙"), List("乙：午饭吃啥"), true, false, true, 1, 2L)
    val approved = List(ApprovedLine(l1, LineAction.Light), ApprovedLine(l2, LineAction.Deep(false)))
    val instr = ChatPromptBuilder.buildApprovedLinesInstruction(approved, lightMaxChars = 32, deepMaxChars = 60)

    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("午饭吃啥"),
      botSelfId = 90001L,
      replyRules = "- 平常一次只接一个话题\n- 只输出你要说的话",
      multiLineInstruction = Some(instr),
      multiLineMode = true,
    )
    built.system should include("各自独立短回，不要把几件事混成一段总结")
    built.system should not include "平常- 本次要同时"
    built.user should include("[L1]")
    built.user should include("[L2]")
  }

  it should "always keep built-in image attribution rule even when external replyRules overrides DefaultRules and vision is false" in {
    val imgUrl = "https://example.com/weird.jpg"
    val hist = Seq(
      record(1L, 2104971390L, s"[CQ:image,file=a.jpg,sub_type=0,url=$imgUrl]", senderName = "对"),
      record(2L, 2104971390L, "看到一张我觉得应该发群里的怪图", senderName = "对"),
    )
    val cur = current("我要鲨了你我在上班", nickname = Some("习子")).copy(
      senderId = 814664044L,
      sender = SenderInfo(814664044L, nickname = Some("习子")),
    )
    val prep = ChatPromptBuilder.prepareDialogueWithPhotos(
      history = hist,
      current = cur,
      botSelfId = 90001L,
      redactHistoryImages = true,
      annotatePhotoSpeakers = true,
    )
    prep.photoSlots.map(s => (s.index, s.speaker)) shouldBe List((1, "对"))

    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = hist,
      current = cur,
      botSelfId = 90001L,
      vision = false, // 模拟下载 400 失败后没有像素送入，仅对话里有图片占位
      replyRules = "- 人称只对准当前这条的说话人",
      preparedDialogue = Some(prep),
    )
    built.user should include("对：[图片#1（对发的）]")
    built.system should include("当前说话人和发图人不是同一人时，不要把别人的图说成当前说话人发的")
    built.system should include("没在对话行或附图归属里看到某人发出该图，就不要说是谁发的")
    built.system should include("图加载不出来")
  }

  it should "instruct not to claim image load failure when only sticker placeholders exist" in {
    val hist = Seq(
      record(1L, 10001L, "[CQ:image,summary=[动画表情],sub_type=1,url=https://x/s.jpg]想救九姐姐", senderName = "习子"),
    )
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = hist,
      current = current("为什么不能救人啊"),
      botSelfId = 90001L,
      vision = false,
      redactHistoryImages = true,
    )
    built.user should include("习子：[表情]想救九姐姐")
    built.system should include("动画表情占位")
    built.system should include("图加载不出来")
  }
}
