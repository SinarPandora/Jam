package o.lartifa.jam.llm

import java.time.{Instant, LocalDateTime, ZoneId}
import java.time.temporal.ChronoUnit
import scala.util.matching.Regex

/**
 * 人物笔记续命 / 退役 / 忘掉 / 墓碑匹配：纯逻辑，不碰库。
 */
object PersonNoteLifecycle {

  final case class FactView(
    id: Long,
    content: String,
    kind: String,
    source: String,
    lastConfirmedAt: LocalDateTime,
  )

  final case class GraceMs(
    address: Long,
    preference: Long,
    impression: Long,
  )

  final case class ApplyResult(
    kept: List[FactView],
    retired: List[FactView],
    confirmedIds: Set[Long],
  )

  private val AddressCorrection: Regex =
    raw"别叫|不要叫|别这么叫|不准叫|别用.{0,6}称呼|别再叫".r

  private val ForgetCue: Regex =
    raw"忘掉|别再提|测试数据|忘了吧|不要再提|删掉.*笔记|别记".r

  def normalizeNeedle(raw: String): String =
    Option(raw).map(_.trim).getOrElse("").take(80)

  def isSuppressed(content: String, needles: Iterable[String]): Boolean = {
    val text = Option(content).map(_.trim).getOrElse("")
    if (text.isEmpty) true
    else
      needles.iterator
        .map(normalizeNeedle)
        .filter(_.nonEmpty)
        .exists(n => text.contains(n) || n.contains(text.take(math.min(text.length, n.length))))
  }

  def filterSuppressed[A](items: List[A], contentOf: A => String, needles: Iterable[String]): List[A] =
    items.filterNot(a => isSuppressed(contentOf(a), needles))

  /** 从攒批片段里抽出「忘掉 xxx」类关键词。 */
  def extractForgetNeedles(snippets: List[String]): List[String] =
    snippets.iterator
      .flatMap(userSides)
      .flatMap { line =>
        if (ForgetCue.findFirstIn(line).isEmpty) Nil
        else {
          val cleaned =
            line
              .replaceAll(raw"忘掉|别再提|测试数据|忘了吧|不要再提|删掉|笔记|的事情|吧|了", " ")
              .replaceAll(raw"[：:\s]+", " ")
              .trim
          val parts = cleaned.split(raw"[，,。！？!?\s]+").toList.map(_.trim).filter(_.length >= 2)
          if (parts.nonEmpty) parts
          else {
            val fallback = line.replaceAll(raw"^.*?忘掉", "").trim
            if (fallback.length >= 2) List(normalizeNeedle(fallback)) else Nil
          }
        }
      }
      .map(normalizeNeedle)
      .filter(_.nonEmpty)
      .distinct
      .toList

  def userSides(snippet: String): List[String] = {
    val s = Option(snippet).map(_.trim).getOrElse("")
    if (s.contains(" / 你：")) {
      val u = s.split(" / 你：", 2).headOption.getOrElse("").stripPrefix("对方：").trim
      if (u.nonEmpty) List(u) else Nil
    } else if (s.startsWith("对方：")) List(s.stripPrefix("对方：").trim)
    else Nil
  }

  def botSides(snippet: String): List[String] = {
    val s = Option(snippet).map(_.trim).getOrElse("")
    if (s.contains(" / 你："))
      s.split(" / 你：", 2).lift(1).map(_.trim).filter(_.nonEmpty).toList
    else if (s.startsWith("你：")) List(s.stripPrefix("你：").trim)
    else Nil
  }

  def contentMatchesText(content: String, text: String, minShare: Int = 3): Boolean = {
    val c = Option(content).map(_.trim).getOrElse("")
    val t = Option(text).map(_.trim).getOrElse("")
    if (c.isEmpty || t.isEmpty) false
    else if (t.contains(c) || c.contains(t)) true
    else {
      val partsHit =
        c.split(raw"[，,。；;、！？!?\s]+")
          .iterator
          .map(_.trim)
          .filter(_.length >= math.min(2, minShare))
          .exists(t.contains)
      if (partsHit) true
      else {
        val n = math.min(math.max(2, minShare), c.length)
        (0 to c.length - n).exists(i => t.contains(c.substring(i, i + n)))
      }
    }
  }

  /** 去重比较用：去首尾空白，统一常见引号。 */
  def normalizeContentForDedupe(content: String): String = {
    val unified =
      Option(content)
        .map(_.trim)
        .getOrElse("")
        .replace('「', '"')
        .replace('」', '"')
        .replace('『', '"')
        .replace('』', '"')
        .replace('\u201c', '"')
        .replace('\u201d', '"')
        .replace('\u2018', '\'')
        .replace('\u2019', '\'')
    // 去掉尾部标点，避免「短句。」被「短句，续写」挡在包含判断外
    unified.replaceAll("""[\s。．.！!？?，,、；;：:]+$""", "")
  }

  private val BookTitle: Regex = raw"《([^》]{2,40})》".r

  private val OpposingCue: Regex =
    raw"讨厌|不喜欢|不想|别提|别再|拒绝|反感".r

  private val AffirmCue: Regex =
    raw"喜欢|爱玩|常玩|感兴趣|会留意|探索".r

  /** 最长连续公共子串长度（去重比较用）。 */
  def longestCommonSubstringLength(a: String, b: String): Int = {
    val x = normalizeContentForDedupe(a)
    val y = normalizeContentForDedupe(b)
    if (x.isEmpty || y.isEmpty) 0
    else {
      val m = x.length
      val n = y.length
      var prev = Array.fill(n + 1)(0)
      var best = 0
      var i = 1
      while (i <= m) {
        val cur = Array.fill(n + 1)(0)
        var j = 1
        while (j <= n) {
          if (x.charAt(i - 1) == y.charAt(j - 1)) {
            cur(j) = prev(j - 1) + 1
            if (cur(j) > best) best = cur(j)
          }
          j += 1
        }
        prev = cur
        i += 1
      }
      best
    }
  }

  def sharedBookTitles(a: String, b: String): Set[String] = {
    val titlesA = BookTitle.findAllMatchIn(Option(a).getOrElse("")).map(_.group(1).trim).filter(_.nonEmpty).toSet
    val titlesB = BookTitle.findAllMatchIn(Option(b).getOrElse("")).map(_.group(1).trim).filter(_.nonEmpty).toSet
    titlesA.intersect(titlesB)
  }

  /** 一正一反（喜欢 vs 讨厌）时不当近义，避免把对立印象捏成一条。 */
  def hasOpposingPolarity(a: String, b: String): Boolean = {
    val x = Option(a).getOrElse("")
    val y = Option(b).getOrElse("")
    def polarity(s: String): Int = {
      val neg = OpposingCue.findFirstIn(s).isDefined
      val pos = AffirmCue.findFirstIn(s).isDefined
      if (neg && !pos) -1
      else if (pos && !neg) 1
      else 0
    }
    val px = polarity(x)
    val py = polarity(y)
    px != 0 && py != 0 && px != py
  }

  /**
   * 同 kind 下是否近义重复：全等、较长包含较短、语序改写（公共子串够长）、
   * 或同书名改写（共享《标题》且正文够长）。对立极性（喜欢/讨厌）不合并。
   */
  def isNearDuplicateContent(a: String, b: String): Boolean = {
    val x = normalizeContentForDedupe(a)
    val y = normalizeContentForDedupe(b)
    if (x.isEmpty || y.isEmpty) false
    else if (x == y) true
    else if (hasOpposingPolarity(x, y)) false
    else {
      val (short, long) = if (x.length <= y.length) (x, y) else (y, x)
      val contained =
        long.contains(short) && short.length >= 6 &&
          (short.length * 2 >= long.length || short.length >= 12)
      if (contained) true
      else {
        val lcs = longestCommonSubstringLength(x, y)
        val minLen = short.length
        // 语序改写：公共子串够长，且占较短条一半以上
        val reorder =
          minLen >= 10 && lcs >= 6 && lcs * 100 >= minLen * 55
        if (reorder) true
        else {
          // 同作品改写：共享《书名/游戏名》，且正文不是一正一反
          val sameTitle =
            minLen >= 14 &&
              lcs >= 4 &&
              sharedBookTitles(x, y).nonEmpty
          sameTitle
        }
      }
    }
  }

  def isNearDuplicateFact(a: FactView, b: FactView): Boolean =
    PersonNoteKinds.normalizeKind(a.kind) == PersonNoteKinds.normalizeKind(b.kind) &&
      isNearDuplicateContent(a.content, b.content)

  final case class CollapseResult(kept: List[FactView], dropped: List[FactView])

  private def preferRank(f: FactView): (Int, Int, Int, Long) =
    (
      if (PersonNoteKinds.normalizeSource(f.source) == PersonNoteKinds.SourceMaster) 0 else 1,
      -normalizeContentForDedupe(f.content).length,
      if (f.id > 0) 0 else 1,
      f.id,
    )

  /**
   * 折叠近义/包含重复：每簇保留 master > 更长正文 > 已有 id。
   * 不跨 kind 合并（称呼不会吃掉偏好）。
   */
  def collapseNearDuplicates(facts: List[FactView]): CollapseResult = {
    if (facts.isEmpty) CollapseResult(Nil, Nil)
    else {
      val ordered = facts.sortBy(preferRank)
      val clusters = scala.collection.mutable.ListBuffer.empty[List[FactView]]
      ordered.foreach { fact =>
        val idx = clusters.indexWhere(_.exists(isNearDuplicateFact(fact, _)))
        if (idx < 0) clusters += List(fact)
        else clusters(idx) = clusters(idx) :+ fact
      }
      val kept = scala.collection.mutable.ListBuffer.empty[FactView]
      val dropped = scala.collection.mutable.ListBuffer.empty[FactView]
      clusters.foreach { cluster =>
        val winner = cluster.minBy(preferRank)
        kept += winner
        cluster.foreach { f => if (f != winner) dropped += f }
      }
      CollapseResult(kept = kept.toList.sortBy(_.id), dropped = dropped.toList)
    }
  }

  def shouldConfirm(fact: FactView, snippets: List[String]): Boolean = {
    if (PersonNoteKinds.normalizeSource(fact.source) == PersonNoteKinds.SourceMaster) false
    else {
      val userText = snippets.flatMap(userSides).mkString("\n")
      val botText = snippets.flatMap(botSides).mkString("\n")
      val kind = PersonNoteKinds.normalizeKind(fact.kind)
      kind match {
        case PersonNoteKinds.Address =>
          val hit = contentMatchesText(fact.content, userText) || contentMatchesText(fact.content, botText)
          val corrected = AddressCorrection.findFirstIn(userText).isDefined
          hit && !corrected
        case _ =>
          contentMatchesText(fact.content, userText)
      }
    }
  }

  def graceFor(kind: String, source: String, grace: GraceMs): Option[Long] =
    if (PersonNoteKinds.normalizeSource(source) == PersonNoteKinds.SourceMaster) None
    else
      PersonNoteKinds.normalizeKind(kind) match {
        case PersonNoteKinds.Address    => Some(math.max(0L, grace.address))
        case PersonNoteKinds.Impression => Some(math.max(0L, grace.impression))
        case _                          => Some(math.max(0L, grace.preference))
      }

  def isExpired(
    fact: FactView,
    now: LocalDateTime,
    grace: GraceMs,
  ): Boolean =
    graceFor(fact.kind, fact.source, grace) match {
      case None => false
      case Some(ms) if ms <= 0 => false
      case Some(ms) =>
        val deadline = fact.lastConfirmedAt.plus(ms, ChronoUnit.MILLIS)
        !deadline.isAfter(now)
    }

  /**
   * 对旧事实应用续命与过期：返回保留列表、退役列表、本批被续命的 id。
   * `incoming` 是合并后的新事实（尚无 id 的用 id=0），会与未退役旧事实按 content 去重合并。
   */
  def applyLifecycle(
    existing: List[FactView],
    incoming: List[FactView],
    snippets: List[String],
    needles: List[String],
    grace: GraceMs,
    now: LocalDateTime = LocalDateTime.now(),
  ): ApplyResult = {
    val forgetNeedles = extractForgetNeedles(snippets)
    val allNeedles = (needles ++ forgetNeedles).map(normalizeNeedle).filter(_.nonEmpty).distinct
    val afterForget =
      existing.partition(f => isSuppressed(f.content, allNeedles) || forgetNeedles.exists(n => contentMatchesText(f.content, n)))
    val retiredByForget = afterForget._1
    val survivors = afterForget._2

    val confirmedIds =
      survivors.iterator.filter(shouldConfirm(_, snippets)).map(_.id).filter(_ > 0L).toSet

    val bumped =
      survivors.map { f =>
        if (confirmedIds.contains(f.id)) f.copy(lastConfirmedAt = now) else f
      }

    val (expired, alive) = bumped.partition(isExpired(_, now, grace))
    val retired = retiredByForget ++ expired

    val aliveContents = alive.map(_.content.trim).toSet
    val incomingKept =
      filterSuppressed(incoming, _.content, allNeedles)
        .map { f =>
          val kind = PersonNoteKinds.normalizeKind(f.kind)
          val source = PersonNoteKinds.normalizeSource(f.source)
          f.copy(kind = kind, source = source, lastConfirmedAt = now)
        }
        .filterNot(f => aliveContents.contains(f.content.trim))

    // 先按正文全等折叠，再近义/包含折叠
    val exactMerged = (alive ++ incomingKept)
      .groupBy(f => normalizeContentForDedupe(f.content))
      .values
      .map(_.minBy(preferRank))
      .toList
    val collapsed = collapseNearDuplicates(exactMerged)
    ApplyResult(
      kept = collapsed.kept.sortBy(_.id),
      retired = retired ++ collapsed.dropped,
      confirmedIds = confirmedIds,
    )
  }

  def millisToLocalDateTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
}
