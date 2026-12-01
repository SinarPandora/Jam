package o.lartifa.jam.llm.gate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class WeakRelevanceSpec extends AnyFlatSpec with Matchers {

  "WeakRelevance" should "hit questions" in {
    WeakRelevance.isRelevant("今天吃啥？", lastWasBot = false) shouldBe true
    WeakRelevance.isRelevant("怎么了", lastWasBot = false) shouldBe true
  }

  it should "hit when last message was bot" in {
    WeakRelevance.isRelevant("嗯", lastWasBot = true) shouldBe true
  }

  it should "hit CQ reply" in {
    WeakRelevance.isRelevant("[CQ:reply,id=1] 好", lastWasBot = false) shouldBe true
  }

  it should "miss plain chatter" in {
    WeakRelevance.isRelevant("下班了", lastWasBot = false) shouldBe false
    WeakRelevance.isRelevant("", lastWasBot = false) shouldBe false
  }
}
