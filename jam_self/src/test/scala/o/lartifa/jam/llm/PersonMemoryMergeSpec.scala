package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PersonMemoryMergeSpec extends AnyFlatSpec with Matchers {

  "PersonMemoryMerge.isBotGlobalMisattribution" should "catch master/admin facts wrongly hung on a speaker" in {
    PersonMemoryMerge.isBotGlobalMisattribution("对方常以“花匠”称呼我的主人。") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("对方常以“花匠”称呼我的主人（管理员），这是固定约定。") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("花匠是你的管理员") shouldBe true
    PersonMemoryMerge.isBotGlobalMisattribution("喜欢喝美式") shouldBe false
    PersonMemoryMerge.isBotGlobalMisattribution("称对方为⑨姐姐") shouldBe false
  }
}
