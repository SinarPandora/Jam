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

  it should "reject conversational pronoun or sentence fragments with 就是" in {
    JargonAutoLearn.extract("这就是我们这个群的特点") shouldBe None
    JargonAutoLearn.extract("我觉得就是普通的花香！") shouldBe None
    JargonAutoLearn.extract("我的第一盆植物其实就是球兰") shouldBe None
    JargonAutoLearn.extract("那最适合的就是虎皮兰，球兰，还有zz plant了（") shouldBe None
    JargonAutoLearn.extract("养植物就是会先死几盆当经验包（") shouldBe None
    JargonAutoLearn.extract("别人抓你抓到了就是随便拿走【】") shouldBe None
    JargonAutoLearn.extract("我这边就是比大连早几天冻雨") shouldBe None
    JargonAutoLearn.extract("如果失败了那我就是claude的狗") shouldBe None
    JargonAutoLearn.extract("没有反派的集数里主角就是反派") shouldBe None
    JargonAutoLearn.extract("喵君就是嫉妒我和艾尔菲斯好！") shouldBe None
    JargonAutoLearn.extract("@艾尔菲斯 就是说 有三个玛雅儒") shouldBe None
  }
}
