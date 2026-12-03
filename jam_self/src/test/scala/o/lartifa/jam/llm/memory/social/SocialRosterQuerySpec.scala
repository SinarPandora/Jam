package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileRecord
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialRosterQuerySpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 3, 18, 0)

  private def profile(qq: Long, name: String, aliases: String = ""): SocialProfileRecord =
    SocialProfileRecord(
      qqId = qq,
      preferredName = name,
      aliases = aliases,
      familiarity = 40,
      affinity = 0,
      stance = "",
      stanceSource = "auto",
      interactionCount = 1,
      lastSeenAt = now,
      updatedAt = now,
    )

  "SocialRosterQuery.detect" should "recognize count / presence / list intents without casual false positives" in {
    SocialRosterQuery.detect("群里有几个杯子") shouldBe Some(
      SocialRosterQuery.Intent.CountByKeyword("杯子"),
    )
    SocialRosterQuery.detect("群里有几个叫杯子的") shouldBe Some(
      SocialRosterQuery.Intent.CountByKeyword("杯子"),
    )
    SocialRosterQuery.detect("认识几个叫杯子的") shouldBe Some(
      SocialRosterQuery.Intent.CountByKeyword("杯子"),
    )
    SocialRosterQuery.detect("群里有几个杯子啊") shouldBe Some(
      SocialRosterQuery.Intent.CountByKeyword("杯子"),
    )
    SocialRosterQuery.detect("猫头鹰在不在群里") shouldBe Some(
      SocialRosterQuery.Intent.PresenceByKeyword("猫头鹰"),
    )
    SocialRosterQuery.detect("群里都有谁") shouldBe Some(SocialRosterQuery.Intent.ListKnown)
    SocialRosterQuery.detect("群里有多少人") shouldBe Some(SocialRosterQuery.Intent.ListKnown)
    SocialRosterQuery.detect("本群几个人啊") shouldBe Some(SocialRosterQuery.Intent.ListKnown)

    // 普通闲聊不应误触发
    SocialRosterQuery.detect("今天天气真好") shouldBe None
    SocialRosterQuery.detect("今天买几个苹果回家") shouldBe None
    SocialRosterQuery.detect("还要等几个小时") shouldBe None
    SocialRosterQuery.detect("你这是几个意思") shouldBe None
  }

  it should "intersect known profiles with group members and exclude bot" in {
    val known = SocialRosterQuery.intersectKnownInGroup(
      profiles = List(
        profile(1L, "杯子"),
        profile(2L, "潜水员"),
        profile(9L, "艾尔菲斯"),
      ),
      members = List(
        GroupMemberInfo(userId = 1L, nickname = "杯", card = "杯子"),
        GroupMemberInfo(userId = 9L, nickname = "bot", card = "艾尔菲斯"),
      ),
      botSelfId = 9L,
    )
    known.map(_.qqId) shouldBe List(1L)
  }

  it should "count keyword hits among known members only and clip large groups" in {
    val known = List(
      SocialRosterQuery.KnownMember(1L, "杯子", Nil, "杯子大人"),
      SocialRosterQuery.KnownMember(2L, "又寸", List("葱"), "又寸"),
    )
    val text = SocialRosterQuery.format(SocialRosterQuery.Intent.CountByKeyword("杯子"), known)
    text should include("1 人")
    text should include("杯子")
    text should include("只按你认识的本群群友统计")

    val many = (1 to 40).map(i => SocialRosterQuery.KnownMember(i.toLong, s"群友$i", Nil, s"名片$i"))
    val clipped = SocialRosterQuery.format(SocialRosterQuery.Intent.ListKnown, many, maxChars = 120)
    clipped.length should be <= 121
    clipped should endWith("…")
  }

  "SocialPromptFormatter" should "preserve rosterHint and render selfAliases even when seat context is long" in {
    val longSpeaker = profile(1L, "很长很长的说话人名字" * 4)
    val others = (2 to 6).map(i => SocialPersonSeat(profile(i.toLong, s"在场群友号码$i" * 3), Nil, isCurrentSpeaker = false)).toList
    val seat = SocialSeatContext(
      speaker = Some(SocialPersonSeat(longSpeaker, Nil, isCurrentSpeaker = true)),
      others = others,
      selfAliases = List("小艾", "果酱妹"),
      rosterHint = Some("你认识的本群群友里，叫「杯子」的有 2 人：杯子、大杯子（只按你认识的本群群友统计）"),
    )
    val formatted = SocialPromptFormatter.format(seat, SocialSettings(maxPromptChars = 200))
    formatted should include("叫「杯子」的有 2 人")

    val selfOnly = SocialSeatContext(
      selfAliases = List("小艾"),
    )
    SocialPromptFormatter.format(selfOnly, SocialSettings()) should include("群友偶尔会叫你：小艾")
  }
}
