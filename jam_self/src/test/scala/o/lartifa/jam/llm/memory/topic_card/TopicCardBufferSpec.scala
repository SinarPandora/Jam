package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.testing.TestSupport

import o.lartifa.jam.llm.ChatDebouncer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import _root_.zio.{Runtime, Task, Unsafe, ZIO}

class TopicCardBufferSpec extends AnyFlatSpec with Matchers {



  "TopicCardBuffer.cleanForMemory" should "keep image/face placeholders after stripping CQ" in {
    TopicCardBuffer.cleanForMemory("看这个[CQ:image,file=a.jpg] 真的吗") shouldBe "看这个[图片] 真的吗"
    TopicCardBuffer.cleanForMemory(
      "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]",
    ) shouldBe "[图片]"
    TopicCardBuffer.cleanForMemory(
      "[CQ:image,summary=[动画表情],file=b.png,sub_type=1,url=https://x/b.png]",
    ) shouldBe "[表情]"
    TopicCardBuffer.cleanForMemory("[CQ:face,id=1]") shouldBe "[表情]"
  }

  "TopicCardBuffer.isSubstantive" should "reject water words but keep image/emoji placeholders" in {
    TopicCardBuffer.isSubstantive("哈哈") shouldBe false
    TopicCardBuffer.isSubstantive("草") shouldBe false
    TopicCardBuffer.isSubstantive("绝区零好玩吗") shouldBe true
    TopicCardBuffer.isSubstantive("[图片]") shouldBe true
    TopicCardBuffer.isSubstantive("[表情]") shouldBe true
  }

  "TopicCardBuffer.offer" should "flush when batch is full" in {
    val buf = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer()))
    val settings = TopicCardSettings(batchSize = 2, batchIdleMs = 60_000L)
    val a = IncomingLine(1, 10, "甲", "今天绝区零开了新图", 1L)
    val b = IncomingLine(2, 11, "乙", "我也想打", 2L)
    val first = TestSupport.runZio(buf.offer("group.1", a, settings, _ => ZIO.unit))
    first shouldBe Nil
    val second = TestSupport.runZio(buf.offer("group.1", b, settings, _ => ZIO.unit))
    second.map(_.text) shouldBe List("今天绝区零开了新图", "我也想打")
    TestSupport.runZio(buf.drain("group.1")) shouldBe Nil
  }

  it should "ignore non-substantive lines" in {
    val buf = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer()))
    val settings = TopicCardSettings(batchSize = 2, batchIdleMs = 60_000L)
    val flushed = TestSupport.runZio(buf.offer("group.1", IncomingLine(1, 10, "甲", "哈哈", 1L), settings, _ => ZIO.unit))
    flushed shouldBe Nil
    TestSupport.runZio(buf.drain("group.1")) shouldBe Nil
  }

  it should "keep pure image lines with sender for topic cards" in {
    val buf = TestSupport.runZio(TopicCardBuffer.make(new ChatDebouncer()))
    val settings = TopicCardSettings(batchSize = 2, batchIdleMs = 60_000L)
    val photo =
      IncomingLine(1, 563939290L, "杯子", "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]", 1L)
    val react = IncomingLine(2, 596973462L, "葱葱", "小偷：没有", 2L)
    val first = TestSupport.runZio(buf.offer("group.1", photo, settings, _ => ZIO.unit))
    first shouldBe Nil
    val second = TestSupport.runZio(buf.offer("group.1", react, settings, _ => ZIO.unit))
    second.map(l => l.senderName -> l.text) shouldBe List(
      "杯子" -> "[图片]",
      "葱葱" -> "小偷：没有",
    )
  }
}
