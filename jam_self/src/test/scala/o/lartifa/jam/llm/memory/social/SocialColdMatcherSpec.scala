package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileFactRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialColdMatcherSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 11, 20, 0)

  private def coldFact(id: Long, content: String, confirm: Int = 1): SocialProfileFactRecord =
    SocialProfileFactRecord(
      id = id,
      qqId = 3985404603L,
      kind = SocialKinds.Preference,
      content = content,
      source = SocialKinds.SourceAuto,
      status = SocialKinds.StatusActive,
      suppressUntil = None,
      lastConfirmedAt = now.minusDays(id),
      updatedAt = now.minusDays(id),
      memoryTier = SocialKinds.TierCold,
      confirmCount = confirm,
    )

  "SocialColdMatcher.extractTokens" should "抽出英文宠物名与中文专名" in {
    val tokens = SocialColdMatcher.extractTokens("养了13岁孟加拉混血猫 mushroom")
    tokens should contain("mushroom")
    tokens.exists(_.contains("孟加拉")) shouldBe true
    tokens should contain("13岁")
  }

  it should "丢掉常见虚词" in {
    SocialColdMatcher.extractTokens("好像可以养了猫") should not contain "好像"
    SocialColdMatcher.extractTokens("好像可以养了猫") should not contain "可以"
  }

  "SocialColdMatcher.matchColdFacts" should "在提到 mushroom 时唤醒冷档案" in {
    val cold = Map(
      3985404603L -> List(
        coldFact(1, "养了13岁孟加拉混血猫 mushroom", confirm = 2),
        coldFact(2, "喜欢晚睡打游戏", confirm = 1),
      ),
    )
    val hit = SocialColdMatcher.matchColdFacts(cold, Seq("mushroom 最近怎么样"), maxPerPerson = 2)
    hit.getOrElse(3985404603L, Nil).map(_.id) shouldBe List(1L)
  }

  it should "限制每人唤醒条数并按确认次数排序" in {
    val cold = Map(
      1L -> List(
        coldFact(10, "mushroom 爱吃罐头", confirm = 1).copy(qqId = 1L),
        coldFact(11, "mushroom 会自己铲屎", confirm = 5).copy(qqId = 1L),
        coldFact(12, "养了猫 mushroom", confirm = 2).copy(qqId = 1L),
      ),
    )
    val hit = SocialColdMatcher.matchColdFacts(cold, Seq("今天 mushroom 怎么样"), maxPerPerson = 2)
    hit.getOrElse(1L, Nil).map(_.id) shouldBe List(11L, 12L)
  }

  it should "未命中实体词时不唤醒" in {
    val cold = Map(1L -> List(coldFact(1, "养了13岁孟加拉混血猫 mushroom").copy(qqId = 1L)))
    SocialColdMatcher.matchColdFacts(cold, Seq("今天天气真好"), maxPerPerson = 2) shouldBe empty
  }

  it should "中文只提到部分专名（如孟加拉猫/浦东）也能唤醒" in {
    val cold = Map(
      1L -> List(
        coldFact(1, "养了13岁孟加拉混血猫 mushroom").copy(qqId = 1L),
        coldFact(2, "住在上海浦东新区").copy(qqId = 1L),
      ),
    )
    SocialColdMatcher.matchColdFacts(cold, Seq("你那只孟加拉猫还好吗"), maxPerPerson = 2).getOrElse(1L, Nil).map(_.id) shouldBe List(1L)
    SocialColdMatcher.matchColdFacts(cold, Seq("上海浦东今天堵车吗"), maxPerPerson = 2).getOrElse(1L, Nil).map(_.id) shouldBe List(2L)
  }
}
