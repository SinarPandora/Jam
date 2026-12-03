package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.llm.ChatDebouncer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import _root_.zio.{Runtime, Task, Unsafe, ZIO}

class TopicCardBufferSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "TopicCardBuffer.cleanForMemory" should "strip image/face CQ and collapse spaces" in {
    TopicCardBuffer.cleanForMemory("看这个[CQ:image,file=a.jpg] 真的吗") shouldBe "看这个 真的吗"
    TopicCardBuffer.cleanForMemory("[CQ:face,id=1]") shouldBe ""
  }

  "TopicCardBuffer.isSubstantive" should "reject water words" in {
    TopicCardBuffer.isSubstantive("哈哈") shouldBe false
    TopicCardBuffer.isSubstantive("草") shouldBe false
    TopicCardBuffer.isSubstantive("绝区零好玩吗") shouldBe true
  }

  "TopicCardBuffer.offer" should "flush when batch is full" in {
    val buf = run(TopicCardBuffer.make(new ChatDebouncer()))
    val settings = TopicCardSettings(batchSize = 2, batchIdleMs = 60_000L)
    val a = IncomingLine(1, 10, "甲", "今天绝区零开了新图", 1L)
    val b = IncomingLine(2, 11, "乙", "我也想打", 2L)
    val first = run(buf.offer("group.1", a, settings, _ => ZIO.unit))
    first shouldBe Nil
    val second = run(buf.offer("group.1", b, settings, _ => ZIO.unit))
    second.map(_.text) shouldBe List("今天绝区零开了新图", "我也想打")
    run(buf.drain("group.1")) shouldBe Nil
  }

  it should "ignore non-substantive lines" in {
    val buf = run(TopicCardBuffer.make(new ChatDebouncer()))
    val settings = TopicCardSettings(batchSize = 2, batchIdleMs = 60_000L)
    val flushed = run(buf.offer("group.1", IncomingLine(1, 10, "甲", "哈哈", 1L), settings, _ => ZIO.unit))
    flushed shouldBe Nil
    run(buf.drain("group.1")) shouldBe Nil
  }
}
