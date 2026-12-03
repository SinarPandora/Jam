package o.lartifa.jam.llm.memory.preference

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class InnatePreferenceExtractorSpec extends AnyFlatSpec with Matchers {

  "InnatePreferenceExtractor" should "extract like/dislike topics and skip generic people" in {
    val raw =
      """喜欢的食物：红茶、酱香饼、可丽饼
        |讨厌的食物：披萨
        |喜欢的人：群聊里的大家，这里个个都是人才，说话又好听
        |喜欢的事：看书、看大家聊天
        |""".stripMargin
    val drafts = InnatePreferenceExtractor.extract(raw)
    drafts.map(_.topic) should contain allOf ("红茶", "酱香饼", "可丽饼", "披萨", "看书", "看大家聊天")
    drafts.exists(_.topic == "群聊里的大家") shouldBe false
    drafts.find(_.topic == "披萨").get.valence should be < 0
    drafts.find(_.topic == "红茶").get.valence should be > 0
  }
}
