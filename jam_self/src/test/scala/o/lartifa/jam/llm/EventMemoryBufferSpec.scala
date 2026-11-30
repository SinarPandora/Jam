package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EventMemoryBufferSpec extends AnyFlatSpec with Matchers {

  "EventMemoryBuffer" should "flush by count per chat key" in {
    val buf = new EventMemoryBuffer()
    buf.observe("group_1", "a", batchSize = 2, batchMs = 0, nowMs = 1) shouldBe None
    buf.observe("group_1", "b", batchSize = 2, batchMs = 0, nowMs = 2) shouldBe Some(List("a", "b"))
  }

  it should "flush by time" in {
    val buf = new EventMemoryBuffer()
    buf.observe("private_1", "x", batchSize = 9, batchMs = 500, nowMs = 0) shouldBe None
    buf.observe("private_1", "y", batchSize = 9, batchMs = 500, nowMs = 500) shouldBe Some(List("x", "y"))
  }
}
