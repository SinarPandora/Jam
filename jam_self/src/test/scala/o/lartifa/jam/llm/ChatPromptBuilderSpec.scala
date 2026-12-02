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

  it should "put a fixed clock hint at the top of the user prompt" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("几点了"),
      botSelfId = 90001L,
      clockHint = "现在是：2026年12月1日 17:03",
    )
    built.user.linesIterator.next() shouldBe "现在是：2026年12月1日 17:03"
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

  it should "pin a sender-focus hard requirement in the user prompt when mentioned" in {
    val history = Seq(
      record(1, 20002L, "[图片]", senderName = "旁人"),
    )
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = history,
      current = current("惹啊啊", nickname = Some("花匠")),
      botSelfId = 90001L,
      senderFocus = true,
      vision = true,
    )
    built.user should include("【本轮硬要求】")
    built.user should include("必须先回上面「花匠」刚说的这一句")
    built.user should include("不能先评最近聊天里别人的图或话")
    built.system should include("绝不要先评历史里别人的图")
  }

  it should "omit sender-focus hard requirement when not mentioned" in {
    val built = ChatPromptBuilder.build(
      persona = "人设A",
      history = Nil,
      current = current("在干嘛"),
      botSelfId = 90001L,
      senderFocus = false,
    )
    built.user should not include "【本轮硬要求】"
  }
}
