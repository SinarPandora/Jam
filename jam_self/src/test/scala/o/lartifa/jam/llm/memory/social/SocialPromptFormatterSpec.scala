package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{
  ChatTopicCardRecord,
  SocialPendingProfileRecord,
  SocialProfileFactRecord,
  SocialProfileRecord,
  SocialRelationRecord,
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialPromptFormatterSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 3, 12, 0)
  private val settings = SocialSettings(maxPromptChars = 120, maxRelations = 2, topicFallbackCards = 1)

  private def profile(
    qq: Long,
    name: String,
    fam: Int,
    aff: Int,
    stance: String = "",
    aliases: String = "",
  ): SocialProfileRecord =
    SocialProfileRecord(
      qqId = qq,
      preferredName = name,
      aliases = aliases,
      familiarity = fam,
      affinity = aff,
      stance = stance,
      stanceSource = "auto",
      interactionCount = 3,
      lastSeenAt = now,
      updatedAt = now,
    )

  "SocialPromptFormatter.describeTone" should "use natural language without raw scores" in {
    val tone = SocialPromptFormatter.describeTone(80, 30, "常互损")
    tone should include("老熟人")
    tone should include("挺有好感")
    tone should include("常互损")
    tone should not include "80"
    tone should not include "30"
  }

  "SocialPromptFormatter.format" should "clip total chars and include fallback topic" in {
    val seat = SocialSeatContext(
      speaker = Some(
        SocialPersonSeat(
          profile = profile(1L, "喵君", 50, 10, "说话随便"),
          facts = List(
            SocialProfileFactRecord(
              id = 1L,
              qqId = 1L,
              kind = "preference",
              content = "喜欢猫",
              source = "auto",
              status = "active",
              suppressUntil = None,
              lastConfirmedAt = now,
              updatedAt = now,
            ),
          ),
          isCurrentSpeaker = true,
        ),
      ),
      others = List(
        SocialPersonSeat(
          profile = profile(2L, "真葱", 40, 0),
          facts = Nil,
          isCurrentSpeaker = false,
        ),
      ),
      relations = List(
        SocialRelationRecord(
          id = 1L,
          userA = 1L,
          userB = 2L,
          relation = "常一起聊技术",
          evidenceCount = 3,
          source = "auto",
          lastSeenAt = now,
          updatedAt = now,
        ),
      ),
      topicFallback = List(
        ChatTopicCardRecord(
          id = 9L,
          chatType = "group",
          chatId = 1L,
          title = "巴菲特新闻",
          summary = "大家在聊长寿和财富",
          participants = "喵君",
          messageCount = 2,
          firstMsgId = 1L,
          lastMsgId = 2L,
          startedAt = now,
          lastActiveAt = now,
          updatedAt = now,
        ),
      ),
    )
    val out = SocialPromptFormatter.format(seat, settings.copy(maxPromptChars = 300))
    out should include("当前说话人")
    out should include("喵君")
    out should include("喵君与真葱：常一起聊技术")
    out should not include "1与2"
    out should not include "50"

    val clipped = SocialPromptFormatter.format(seat, settings)
    clipped.length should be <= settings.maxPromptChars + 1 // may append …
  }

  it should "surface aliases and highlight the mentioned nickname" in {
    val priest = profile(814664044L, "神父", 40, 0, aliases = SocialAliasCodec.encode(List("习", "神父大人")))
    val line = SocialPromptFormatter.formatPerson(
      qqId = priest.qqId,
      profile = priest,
      facts = Nil,
      highlightedAliases = List("习"),
    )
    line should include("神父")
    line should include("也叫：习")
    line should include("神父大人")

    val seat = SocialSeatContext(
      others = List(
        SocialPersonSeat(
          profile = priest,
          facts = Nil,
          isCurrentSpeaker = false,
          highlightedAliases = List("习"),
        ),
      ),
    )
    val out = SocialPromptFormatter.format(seat, settings.copy(maxPromptChars = 300))
    out should include("也叫：习")
  }

  it should "omit suppressed aliases from 也叫 even if still stored on the profile" in {
    val xizi =
      profile(
        814664044L,
        "习子",
        40,
        0,
        aliases = SocialAliasCodec.encode(List("兔子", "兔", "神父今天填坑了吗")),
      )
    val line = SocialPromptFormatter.formatPerson(
      qqId = xizi.qqId,
      profile = xizi,
      facts = Nil,
      highlightedAliases = List("神父今天填坑了吗"),
      suppressedAliases = List("神父", "神父今天填坑了吗"),
    )
    line should include("习子")
    line should include("也叫：兔子")
    line should not include "神父"
  }

  it should "format pending mentions with introducer name" in {
    val seat = SocialSeatContext(
      pendingMentions = List(
        SocialPendingProfileRecord(
          id = 1L,
          chatType = "group",
          chatId = 1L,
          name = "阿明",
          aliases = "大猫",
          facts = "很会画画",
          introducerQq = 1L,
          relationHint = "画友",
          status = SocialKinds.PendingStatusPending,
          claimedQq = None,
          createdAt = now,
          updatedAt = now,
        ),
      ),
      extraNamesByQq = Map(1L -> "喵君"),
    )
    val out = SocialPromptFormatter.format(seat, settings.copy(maxPromptChars = 300))
    out should include("刚听群友提过但还没认出本人")
    out should include("阿明（很会画画；与喵君：画友）")
  }

  it should "prioritize master facts and newest confirmed auto facts before clipping to 3" in {
    val p = profile(9L, "花匠", 80, 20)
    def mkFact(id: Long, content: String, source: String, minsAgo: Long) =
      SocialProfileFactRecord(
        id = id,
        qqId = 9L,
        kind = SocialKinds.Impression,
        content = content,
        source = source,
        status = SocialKinds.StatusActive,
        suppressUntil = None,
        lastConfirmedAt = now.minusMinutes(minsAgo),
        updatedAt = now.minusMinutes(minsAgo),
      )
    val facts = List(
      mkFact(1L, "陈年旧印象一", SocialKinds.SourceAuto, 500),
      mkFact(2L, "陈年旧印象二", SocialKinds.SourceAuto, 400),
      mkFact(3L, "最新近况三", SocialKinds.SourceAuto, 5),
      mkFact(4L, "最新近况四", SocialKinds.SourceAuto, 2),
      mkFact(5L, "主人锁定备注", SocialKinds.SourceMaster, 900),
    )
    val line = SocialPromptFormatter.formatPerson(9L, p, facts)
    line should include("主人锁定备注")
    line should include("最新近况四")
    line should include("最新近况三")
    line should not include "陈年旧印象一"
  }
}
