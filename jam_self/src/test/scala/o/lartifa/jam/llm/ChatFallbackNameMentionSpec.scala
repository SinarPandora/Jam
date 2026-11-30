package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ChatFallbackNameMentionSpec extends AnyFlatSpec with Matchers {

  "ChatFallbackService.mentionsCharacterName" should "hit when message contains character name" in {
    ChatFallbackService.mentionsCharacterName("艾尔菲斯你看这个", "艾尔菲斯") shouldBe true
    ChatFallbackService.mentionsCharacterName("嘿，果酱", "果酱") shouldBe true
  }

  it should "miss when name absent or blank" in {
    ChatFallbackService.mentionsCharacterName("今天吃啥", "艾尔菲斯") shouldBe false
    ChatFallbackService.mentionsCharacterName("艾尔菲斯", "") shouldBe false
    ChatFallbackService.mentionsCharacterName("艾尔菲斯", "   ") shouldBe false
    ChatFallbackService.mentionsCharacterName(null, "果酱") shouldBe false
  }
}
