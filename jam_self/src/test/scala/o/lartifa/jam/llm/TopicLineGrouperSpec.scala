package o.lartifa.jam.llm

import o.lartifa.jam.llm.TopicLineGrouper.LineMessage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TopicLineGrouperSpec extends AnyFlatSpec with Matchers {

  private val botId = 90001L
  private val now = 1_000_000L

  private def msg(
    msgId: Long,
    senderId: Long,
    senderName: String,
    text: String,
    ageMs: Long = 5000L,
    isBot: Boolean = false,
    quotedBot: Boolean = false,
  ): LineMessage =
    LineMessage(
      messageId = msgId,
      senderId = senderId,
      senderName = senderName,
      rawText = text,
      expandedText = text,
      timestampMs = now - ageMs,
      isBot = isBot,
      quotedBot = quotedBot,
    )

  "TopicLineGrouper.group" should "only consider messages after bot's last non-empty reply and cluster by quote/speaker/topic" in {
    val history = Seq(
      msg(10L, 1L, "甲", "昨晚打游戏", 60_000L),
      msg(11L, botId, "艾尔菲斯", "我也玩了一把", 50_000L, isBot = true),
      msg(12L, 1L, "甲", "话说部署又报错了", 20_000L),
      msg(13L, 2L, "乙", "[CQ:reply,id=12] 日志发我看看", 18_000L),
      msg(14L, 3L, "丙", "中午吃猪脚饭吗？", 10_000L),
      msg(15L, 4L, "丁", "嗯", 8_000L),
      msg(16L, 5L, "戊", "[CQ:at,qq=90001] 艾尔菲斯怎么看", 3_000L),
    )

    val lines = TopicLineGrouper.group(
      historyChronological = history,
      botSelfId = botId,
      characterName = "艾尔菲斯",
      maxLines = 4,
      nowMs = now,
    )

    // 纯水词「嗯」在有其他实质消息时被过滤
    lines.size shouldBe 3
    lines.map(_.id) shouldBe List("L1", "L2", "L3")
    lines(0).turns shouldBe List("甲：话说部署又报错了", "乙：[CQ:reply,id=12] 日志发我看看")
    lines(0).lastMessageId shouldBe 13L
    lines(1).hasQuestion shouldBe true
    lines(2).mentionsOrQuotesBot shouldBe true
    lines(2).isLatest shouldBe true
  }

  it should "cap at maxLines while prioritizing latest and bot-mentioned lines, preserving chronological order" in {
    val history = Seq(
      msg(21L, 1L, "甲", "聊天气好热", 40_000L),
      msg(22L, 2L, "乙", "艾尔菲斯帮我看下代码", 35_000L),
      msg(23L, 3L, "丙", "周末去爬山吗", 30_000L),
      msg(24L, 4L, "丁", "快递到了", 20_000L),
      msg(25L, 5L, "戊", "新番更新了", 10_000L),
      msg(26L, 6L, "己", "键盘轴体选哪个", 2_000L),
    )

    val lines = TopicLineGrouper.group(
      historyChronological = history,
      botSelfId = botId,
      characterName = "艾尔菲斯",
      maxLines = 4,
      nowMs = now,
    )

    lines.size shouldBe 4
    lines.map(_.id) shouldBe List("L1", "L2", "L3", "L4")
    lines.exists(_.mentionsOrQuotesBot) shouldBe true
    lines.last.isLatest shouldBe true
    lines.last.lastMessageId shouldBe 26L
  }
}
