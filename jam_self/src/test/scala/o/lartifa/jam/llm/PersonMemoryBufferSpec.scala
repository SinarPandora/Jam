package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PersonMemoryBufferSpec extends AnyFlatSpec with Matchers {

  "PersonMemoryBuffer" should "flush when batch size is reached" in {
    val buf = new PersonMemoryBuffer()
    buf.observe(1L, "a", batchSize = 3, batchMs = 60_000, nowMs = 1000) shouldBe None
    buf.observe(1L, "b", batchSize = 3, batchMs = 60_000, nowMs = 1001) shouldBe None
    buf.observe(1L, "c", batchSize = 3, batchMs = 60_000, nowMs = 1002) shouldBe Some(
      List("a", "b", "c"),
    )
    buf.pendingCount(1L) shouldBe 0
  }

  it should "flush when batch time elapses even below size" in {
    val buf = new PersonMemoryBuffer()
    buf.observe(2L, "x", batchSize = 10, batchMs = 1000, nowMs = 0) shouldBe None
    buf.observe(2L, "y", batchSize = 10, batchMs = 1000, nowMs = 999) shouldBe None
    buf.observe(2L, "z", batchSize = 10, batchMs = 1000, nowMs = 1000) shouldBe Some(
      List("x", "y", "z"),
    )
  }

  it should "isolate senders" in {
    val buf = new PersonMemoryBuffer()
    buf.observe(1L, "a", batchSize = 2, batchMs = 0, nowMs = 1) shouldBe None
    buf.observe(2L, "b", batchSize = 2, batchMs = 0, nowMs = 1) shouldBe None
    buf.observe(1L, "c", batchSize = 2, batchMs = 0, nowMs = 2) shouldBe Some(List("a", "c"))
    buf.pendingCount(2L) shouldBe 1
  }

  it should "ignore blank lines" in {
    val buf = new PersonMemoryBuffer()
    buf.observe(1L, "  ", batchSize = 1, batchMs = 0) shouldBe None
    buf.pendingCount(1L) shouldBe 0
  }
}
