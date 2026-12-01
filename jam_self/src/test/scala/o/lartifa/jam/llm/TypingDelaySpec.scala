package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TypingDelaySpec extends AnyFlatSpec with Matchers {

  "TypingDelay.millis" should "floor a short line and cap a long one" in {
    TypingDelay.millis("嗯", charsPerSec = 15, maxMs = 3000) shouldBe TypingDelay.MinMs
    TypingDelay.millis("啊" * 200, charsPerSec = 15, maxMs = 3000) shouldBe 3000L
  }

  it should "scale a middle-length line by characters per second" in {
    TypingDelay.millis("一二三四五六七八九十一二三四五", charsPerSec = 15, maxMs = 3000) shouldBe 1000L
  }
}
