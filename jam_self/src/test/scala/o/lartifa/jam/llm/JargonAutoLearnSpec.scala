package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class JargonAutoLearnSpec extends AnyFlatSpec with Matchers {

  "JargonAutoLearn.extract" should "parse short definitions" in {
    JargonAutoLearn.extract("绝绝子就是特别好") shouldBe Some(
      JargonAutoLearn.Learned("绝绝子", "特别好"),
    )
    JargonAutoLearn.extract("NSFW是指不宜工作时打开") shouldBe Some(
      JargonAutoLearn.Learned("NSFW", "不宜工作时打开"),
    )
    JargonAutoLearn.extract("foo=bar") shouldBe Some(JargonAutoLearn.Learned("foo", "bar"))
  }

  it should "reject long or empty-looking lines" in {
    JargonAutoLearn.extract("") shouldBe None
    JargonAutoLearn.extract("今天天气真好") shouldBe None
    JargonAutoLearn.extract("a就是a") shouldBe None
    JargonAutoLearn.extract("这是一句很长很长很长很长很长很长很长很长很长很长很长很长很长的话就是释义") shouldBe None
    JargonAutoLearn.extract("玛雅茹：也不冷啊，就是耳朵不见了.jpg") shouldBe None
    JargonAutoLearn.extract("[CQ:at,qq=1615171198] 帮我看看今天中午吃什么比较合适呀") shouldBe None
  }
}
