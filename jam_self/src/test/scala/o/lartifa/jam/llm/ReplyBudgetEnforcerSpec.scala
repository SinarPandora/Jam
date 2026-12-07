package o.lartifa.jam.llm

import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.TopicLineGrouper.CandidateLine
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplyBudgetEnforcerSpec extends AnyFlatSpec with Matchers {

  private def line(
    id: String,
    msgId: Long,
    isLatest: Boolean = false,
    mentionsOrQuotesBot: Boolean = false,
    hasQuestion: Boolean = false,
    turnCount: Int = 1,
  ): CandidateLine =
    CandidateLine(
      id = id,
      lastMessageId = msgId,
      lastSenderId = msgId,
      speakers = List(s"U$msgId"),
      turns = List(s"U$msgId：hi"),
      isLatest = isLatest,
      mentionsOrQuotesBot = mentionsOrQuotesBot,
      hasQuestion = hasQuestion,
      turnCount = turnCount,
      lastAtMs = msgId * 1000L,
    )

  "ReplyBudgetEnforcer.enforce" should "cap at 1 Deep + 2 Light and demote extra Deep to Light" in {
    val lines = List(
      line("L1", 10L, mentionsOrQuotesBot = true, hasQuestion = true),
      line("L2", 20L, hasQuestion = true, turnCount = 2),
      line("L3", 30L, turnCount = 3),
      line("L4", 40L, isLatest = true),
    )
    val judgments = Map(
      "L1" -> LineAction.Deep(think = true),
      "L2" -> LineAction.Deep(think = false),
      "L3" -> LineAction.Light,
      "L4" -> LineAction.Light,
    )

    val approved = ReplyBudgetEnforcer.enforce(lines, judgments, maxDeep = 1, maxLight = 2)
    approved shouldBe List(
      ApprovedLine(lines(0), LineAction.Deep(think = true)),
      ApprovedLine(lines(1), LineAction.Light),
      ApprovedLine(lines(2), LineAction.Light),
    )
  }

  it should "return Nil when all lines are Skip or judgments empty" in {
    val lines = List(line("L1", 10L, isLatest = true))
    ReplyBudgetEnforcer.enforce(lines, Map("L1" -> LineAction.Skip)) shouldBe Nil
    ReplyBudgetEnforcer.enforce(lines, Map.empty) shouldBe Nil
  }

  it should "prioritize mentionsOrQuotesBot > hasQuestion > turnCount > isLatest without speaker bias" in {
    val l1 = line("L1", 10L, mentionsOrQuotesBot = false, hasQuestion = false, turnCount = 1, isLatest = false)
    val l2 = line("L2", 20L, mentionsOrQuotesBot = false, hasQuestion = true, turnCount = 1, isLatest = false)
    val l3 = line("L3", 30L, mentionsOrQuotesBot = true, hasQuestion = false, turnCount = 1, isLatest = false)
    val l4 = line("L4", 40L, mentionsOrQuotesBot = false, hasQuestion = false, turnCount = 2, isLatest = true)

    val judgments = Map(
      "L1" -> LineAction.Light,
      "L2" -> LineAction.Light,
      "L3" -> LineAction.Light,
      "L4" -> LineAction.Light,
    )

    val approved = ReplyBudgetEnforcer.enforce(List(l1, l2, l3, l4), judgments, maxDeep = 1, maxLight = 2)
    // L3 (点名) 与 L2 (问句) 胜出，返回按时间正序 L2, L3
    approved.map(_.line.id) shouldBe List("L2", "L3")
  }
}
