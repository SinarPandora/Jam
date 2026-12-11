package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileFactRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class SocialFactConsolidatorSpec extends AnyFlatSpec with Matchers {

  private val now = LocalDateTime.of(2026, 12, 3, 22, 0)

  private def fact(
    id: Long,
    kind: String,
    content: String,
    scope: String = SocialKinds.ScopeGlobal,
    sourceChat: String = "",
    source: String = SocialKinds.SourceAuto,
  ): SocialProfileFactRecord =
    SocialProfileFactRecord(
      id = id,
      qqId = 3985404603L,
      kind = kind,
      content = content,
      source = source,
      status = SocialKinds.StatusActive,
      suppressUntil = None,
      lastConfirmedAt = now,
      updatedAt = now,
      scope = scope,
      sourceChat = sourceChat,
    )

  "SocialFactConsolidator.partitionByBucket" should "separate global and per-chat buckets while excluding master locks" in {
    val rows = List(
      fact(1L, SocialKinds.Address, s"${SocialKinds.MasterNameLockPrefix}马雅茹", source = SocialKinds.SourceMaster),
      fact(2L, SocialKinds.Preference, "居家办公", scope = SocialKinds.ScopeGlobal),
      fact(3L, SocialKinds.Impression, "爱玩中二设定", scope = SocialKinds.ScopeChat, sourceChat = "group_1"),
      fact(4L, SocialKinds.Impression, "工作严谨", scope = SocialKinds.ScopeChat, sourceChat = "group_2"),
      fact(5L, SocialKinds.Preference, "固定称呼", scope = SocialKinds.ScopeGlobal, source = SocialKinds.SourceMaster),
    )
    val parts = SocialFactConsolidator.partitionByBucket(rows)
    parts.keySet shouldBe Set(
      SocialFactConsolidator.BucketKey(SocialKinds.ScopeGlobal, ""),
      SocialFactConsolidator.BucketKey(SocialKinds.ScopeChat, "group_1"),
      SocialFactConsolidator.BucketKey(SocialKinds.ScopeChat, "group_2"),
    )
    val g = parts(SocialFactConsolidator.BucketKey(SocialKinds.ScopeGlobal, ""))
    g.autoFacts.map(_.id) shouldBe List(2L)
    g.masterFacts.map(_.id) shouldBe List(5L) // lock prefix excluded
  }

  "SocialFactConsolidator.buildGlobalPrompt" should "never include chat-scoped facts" in {
    val gAuto = List(
      fact(1L, SocialKinds.Preference, "冬天怕冷"),
      fact(2L, SocialKinds.Preference, "喜欢窝在被炉里但会犯困"),
      fact(3L, SocialKinds.Preference, "居家办公"),
      fact(4L, SocialKinds.Preference, "爱吃拔丝红薯"),
    )
    val prompt = SocialFactConsolidator.buildGlobalPrompt(gAuto, Nil)
    prompt.user should include("冬天怕冷")
    prompt.user should not include "中二设定"
  }

  "SocialFactConsolidator.parseAndValidateGlobal" should "reject empty or non-reducing outputs and lock scope to global" in {
    val before = (1L to 4L).map(i => fact(i, SocialKinds.Preference, s"偏好条目内容较长$i")).toList
    SocialFactConsolidator.parseAndValidateGlobal(3985L, """{"facts":[]}""", before, Nil) shouldBe None

    // 4 条合并成 2 条：合法；即使模型误标 impression 也只落成 preference
    val valid = SocialFactConsolidator.parseAndValidateGlobal(
      3985L,
      """{"facts":[{"kind":"impression","content":"居家办公、冬天怕冷爱窝被炉"},{"kind":"preference","content":"爱吃拔丝红薯"}]}""",
      before,
      Nil,
    )
    valid.map(_.size) shouldBe Some(2)
    valid.get.foreach { d =>
      d.scope shouldBe SocialKinds.ScopeGlobal
      d.sourceChat shouldBe ""
      d.kind shouldBe SocialKinds.Preference
    }
  }

  "SocialFactConsolidator.parseAndValidateChat" should "allow dropping chat address/preference covered by global, but reject dropping all impressions" in {
    val bucket = SocialFactConsolidator.BucketKey(SocialKinds.ScopeChat, "group_713201079")
    val globalReadOnly = List(fact(10L, SocialKinds.Address, "网名 mayaru，群友也叫玛雅蠕、老玛"))

    // 仅含被全局覆盖的 address/preference 时，允许输出空列表收起本群冗余
    val onlyAddr = List(
      fact(11L, SocialKinds.Address, "群里按发音也叫玛雅蠕", SocialKinds.ScopeChat, "group_713201079"),
    )
    val cleared = SocialFactConsolidator.parseAndValidateChat(
      3985L,
      bucket,
      """{"facts":[]}""",
      beforeAuto = onlyAddr,
      masterReadOnly = Nil,
      globalReadOnly = globalReadOnly,
    )
    cleared shouldBe Some(Nil)

    // 原本含 impression 时，模型若把 impression 全丢掉则拒收，防止小圈子评价误删
    val withImp = List(
      fact(11L, SocialKinds.Address, "群里按发音也叫玛雅蠕", SocialKinds.ScopeChat, "group_713201079"),
      fact(12L, SocialKinds.Impression, "爱玩中二设定，自称法王手下", SocialKinds.ScopeChat, "group_713201079"),
      fact(13L, SocialKinds.Impression, "喜欢自称邪恶的快乐触手", SocialKinds.ScopeChat, "group_713201079"),
    )
    SocialFactConsolidator.parseAndValidateChat(
      3985L,
      bucket,
      """{"facts":[]}""",
      beforeAuto = withImp,
      masterReadOnly = Nil,
      globalReadOnly = globalReadOnly,
    ) shouldBe None

    // 正常合并本群两条 impression 并省掉被全局覆盖的 address → 保留在原群桶
    val merged = SocialFactConsolidator.parseAndValidateChat(
      3985L,
      bucket,
      """{"facts":[{"kind":"impression","content":"爱玩中二设定，自称快乐触手和法王手下"}]}""",
      beforeAuto = withImp,
      masterReadOnly = Nil,
      globalReadOnly = globalReadOnly,
    )
    merged.map(_.size) shouldBe Some(1)
    merged.get.head.scope shouldBe SocialKinds.ScopeChat
    merged.get.head.sourceChat shouldBe "group_713201079"
    merged.get.head.kind shouldBe SocialKinds.Impression
  }

  "SocialFactConsolidator.buildGlobalPrompt" should "order auto facts newest-first for contradiction resolution" in {
    val older = fact(1L, SocialKinds.Preference, "以前住大连").copy(lastConfirmedAt = now.minusDays(5))
    val newer = fact(2L, SocialKinds.Preference, "最近搬来成都").copy(lastConfirmedAt = now)
    val prompt = SocialFactConsolidator.buildGlobalPrompt(List(older, newer), Nil)
    prompt.user.indexOf("最近搬来成都") should be < prompt.user.indexOf("以前住大连")
    prompt.system should include("互相矛盾")
    prompt.system should include("必须保留人名、宠物名")
  }
}
