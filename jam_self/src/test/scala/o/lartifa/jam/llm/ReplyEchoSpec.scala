package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class ReplyEchoSpec extends AnyFlatSpec with Matchers {

  private def own(text: String, sender: Long = 9L, messageId: Long = 0L): MessageRecord =
    MessageRecord(
      id = 1L,
      message = text,
      messageId = messageId,
      senderId = sender,
      selfId = 9L,
      postType = if (messageId < 0) "placeholder" else "message",
      timestamp = LocalDateTime.now(),
    )

  "ReplyEcho.tooClose" should "treat the same line and a punctuation-only change as echoes" in {
    ReplyEcho.tooClose("不会用那个啦", Seq("不会用那个啦")) shouldBe true
    ReplyEcho.tooClose("不会用那个啦。", Seq("不会用那个啦")) shouldBe true
    ReplyEcho.tooClose("不会用那个啦()", Seq("不会用那个啦")) shouldBe true
  }

  it should "keep a clearly different line" in {
    ReplyEcho.tooClose("今天风挺大", Seq("不会用那个啦")) shouldBe false
  }

  "ReplyEcho.recentOwn" should "keep the newest own lines and skip placeholders" in {
    val lines = ReplyEcho.recentOwn(
      Seq(
        own("最新"),
        own("占位", messageId = -1L),
        own("别人说的", sender = 3L, messageId = 8L),
        own("更早"),
      ),
      selfId = 9L,
      limit = 5,
    )
    lines shouldBe Seq("最新", "更早")
  }
}
