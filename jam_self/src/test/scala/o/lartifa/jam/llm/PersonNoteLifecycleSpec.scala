package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.LocalDateTime

class PersonNoteLifecycleSpec extends AnyFlatSpec with Matchers {

  private val grace = PersonNoteLifecycle.GraceMs(
    address = 90L * 24 * 3600 * 1000,
    preference = 21L * 24 * 3600 * 1000,
    impression = 7L * 24 * 3600 * 1000,
  )

  private def fact(
    id: Long,
    content: String,
    kind: String,
    source: String = PersonNoteKinds.SourceAuto,
    confirmed: LocalDateTime = LocalDateTime.now(),
  ) =
    PersonNoteLifecycle.FactView(id, content, kind, source, confirmed)

  "PersonNoteLifecycle.shouldConfirm" should "renew preference only from user text" in {
    val f = fact(1, "喜欢小笼包", PersonNoteKinds.Preference)
    PersonNoteLifecycle.shouldConfirm(f, List("对方：今晚吃小笼包吧 / 你：好")) shouldBe true
    PersonNoteLifecycle.shouldConfirm(f, List("对方：晚上好 / 你：晚上小笼包，香菜别放")) shouldBe false
  }

  it should "renew address when used without correction" in {
    val f = fact(2, "称对方为⑨姐姐", PersonNoteKinds.Address)
    PersonNoteLifecycle.shouldConfirm(f, List("你：⑨姐姐好")) shouldBe true
    PersonNoteLifecycle.shouldConfirm(f, List("对方：别叫我⑨姐姐 / 你：好")) shouldBe false
  }

  "PersonNoteLifecycle.extractForgetNeedles" should "pick keywords from forget cues" in {
    val needles = PersonNoteLifecycle.extractForgetNeedles(List("对方：忘掉小笼包的事情"))
    needles.exists(_.contains("小笼包")) shouldBe true
  }

  "PersonNoteLifecycle.applyLifecycle" should "retire expired preference and keep master" in {
    val now = LocalDateTime.now()
    val oldPref = fact(1, "小笼包", PersonNoteKinds.Preference, confirmed = now.minusDays(30))
    val master = fact(2, "喜欢美式", PersonNoteKinds.Preference, PersonNoteKinds.SourceMaster, now.minusDays(100))
    val applied = PersonNoteLifecycle.applyLifecycle(
      existing = List(oldPref, master),
      incoming = Nil,
      snippets = Nil,
      needles = Nil,
      grace = grace,
      now = now,
    )
    applied.retired.map(_.id) should contain(1L)
    applied.kept.map(_.id) should contain(2L)
  }

  it should "filter suppressed incoming drafts" in {
    val now = LocalDateTime.now()
    val applied = PersonNoteLifecycle.applyLifecycle(
      existing = Nil,
      incoming = List(fact(0, "晚上想吃小笼包", PersonNoteKinds.Preference)),
      snippets = Nil,
      needles = List("小笼包"),
      grace = grace,
      now = now,
    )
    applied.kept shouldBe empty
  }

  it should "collapse exact and containment near-duplicates within the same kind" in {
    val now = LocalDateTime.now()
    val long =
      fact(
        1,
        "对方对生鸡肉有顾虑，觉得会有鸡腥味，不太能接受生食肉类，对鱼腥味也敏感。",
        PersonNoteKinds.Preference,
        confirmed = now,
      )
    val short =
      fact(2, "对方对生鸡肉有顾虑，觉得会有鸡腥味，不太能接受生食肉类。", PersonNoteKinds.Preference, confirmed = now)
    val twin = fact(3, "称呼对方为“花匠”。", PersonNoteKinds.Address, confirmed = now)
    val twin2 = fact(4, "称呼对方为「花匠」。", PersonNoteKinds.Address, confirmed = now)
    val other = fact(5, "对方对鸟类识别有兴趣", PersonNoteKinds.Preference, confirmed = now)
    val collapsed =
      PersonNoteLifecycle.collapseNearDuplicates(List(long, short, twin, twin2, other))
    collapsed.kept.map(_.id).toSet shouldBe Set(1L, 3L, 5L) // or 4 if 3 wins - prefer longer then lower id
    // address twins: same length after normalize → prefer lower id 3
    collapsed.kept.exists(_.id == 3L) || collapsed.kept.exists(_.id == 4L) shouldBe true
    collapsed.kept.count(f => PersonNoteKinds.normalizeKind(f.kind) == PersonNoteKinds.Address) shouldBe 1
    collapsed.kept.count(_.content.contains("生鸡肉")) shouldBe 1
    collapsed.dropped.map(_.id).toSet should contain(2L)

    val applied = PersonNoteLifecycle.applyLifecycle(
      existing = List(long, short, twin, twin2, other),
      incoming = Nil,
      snippets = Nil,
      needles = Nil,
      grace = grace,
      now = now,
    )
    applied.kept.count(_.content.contains("生鸡肉")) shouldBe 1
    applied.kept.count(f => PersonNoteKinds.normalizeKind(f.kind) == PersonNoteKinds.Address) shouldBe 1
    applied.retired.map(_.id).toSet should contain(2L)
  }

  it should "treat same-title paraphrase and reorder as near-duplicates" in {
    val now = LocalDateTime.now()
    val a =
      fact(
        1,
        "对方喜欢探索《女王魔域》相关内容，会留意其中的设定与玩法。",
        PersonNoteKinds.Preference,
        confirmed = now,
      )
    val b =
      fact(
        2,
        "对方对《女王魔域》感兴趣，喜欢探索相关设定。",
        PersonNoteKinds.Preference,
        confirmed = now,
      )
    val reorderA = fact(3, "对方晚上常玩王国保卫战", PersonNoteKinds.Preference, confirmed = now)
    val reorderB =
      fact(4, "对方经常玩王国保卫战，晚上比较多", PersonNoteKinds.Preference, confirmed = now)
    val unrelated = fact(5, "对方喜欢小笼包", PersonNoteKinds.Preference, confirmed = now)
    PersonNoteLifecycle.isNearDuplicateContent(a.content, b.content) shouldBe true
    PersonNoteLifecycle.isNearDuplicateContent(reorderA.content, reorderB.content) shouldBe true
    PersonNoteLifecycle.isNearDuplicateContent("对方喜欢小笼包", "对方喜欢猫咪") shouldBe false
    PersonNoteLifecycle.isNearDuplicateContent(
      "对方喜欢《女王魔域》",
      "对方讨厌《女王魔域》，不想再玩",
    ) shouldBe false

    val collapsed =
      PersonNoteLifecycle.collapseNearDuplicates(List(a, b, reorderA, reorderB, unrelated))
    collapsed.kept.count(_.content.contains("女王魔域")) shouldBe 1
    collapsed.kept.count(_.content.contains("王国保卫战")) shouldBe 1
    collapsed.kept.map(_.id).toSet should contain(5L)
  }
}

class PersonNoteConsolidateSpec extends AnyFlatSpec with Matchers {

  "PersonNoteConsolidate" should "ask to merge duplicates without inventing facts" in {
    val p =
      PersonNoteConsolidate.buildPrompt(
        List(
          "preference|对方喜欢探索《女王魔域》相关内容，会留意其中的设定与玩法。",
          "preference|对方对《女王魔域》感兴趣，喜欢探索相关设定。",
        ),
      )
    p.system should include("禁止发明新事实")
    p.user should include("女王魔域")
    p.user should include("重复项合并")
  }

  it should "detect unchanged fact sets" in {
    val now = LocalDateTime.now()
    val views =
      List(
        PersonNoteLifecycle.FactView(1, "喜欢猫", PersonNoteKinds.Preference, PersonNoteKinds.SourceAuto, now),
      )
    val drafts = List(PersonMemoryMerge.DraftFact(PersonNoteKinds.Preference, "喜欢猫"))
    PersonNoteConsolidate.sameFactSet(views, drafts) shouldBe true
    PersonNoteConsolidate.sameFactSet(
      views,
      List(PersonMemoryMerge.DraftFact(PersonNoteKinds.Preference, "喜欢狗")),
    ) shouldBe false
  }
}
