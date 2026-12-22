package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.memory.preference.PreferenceMatcher.CachedPreference
import o.lartifa.jam.llm.memory.preference.PreferenceStance
import o.lartifa.jam.llm.memory.preference.PreferenceStance.Love

/**
 * 写话题卡时把聊天里出现过的喜欢词留在标题或摘要里，避免总结改写成别的事后选题对不上。
 */
object TopicCardLoveKeep {
  val SummaryMax: Int = 260

  def loveWordsFrom(cache: Seq[CachedPreference]): List[String] =
    cache.iterator
      .filter(c => PreferenceStance.fromAxes(c.record.valence, c.record.engagement) == Love)
      .flatMap(c => c.keywords ++ List(c.record.topic))
      .map(_.trim)
      .filter(_.length >= 2)
      .toList
      .distinct

  def wordsIn(text: String, loveWords: Seq[String]): List[String] = {
    val hay = Option(text).getOrElse("").toLowerCase
    loveWords.iterator
      .map(_.trim)
      .filter(w => w.length >= 2 && hay.contains(w.toLowerCase))
      .toList
      .distinct
  }

  def keepOnFace(
    title: String,
    summary: String,
    sources: Seq[String],
    loveWords: Seq[String],
    summaryMax: Int = SummaryMax,
  ): (String, String) = {
    val face = s"${Option(title).getOrElse("")} ${Option(summary).getOrElse("")}"
    val hay = (sources :+ face).mkString("\n")
    val missing = wordsIn(hay, loveWords).filterNot(w => containsWord(face, w))
    if (missing.isEmpty) (title, summary)
    else (title, appendWords(summary, missing, summaryMax))
  }

  def keepActions(
    actions: List[TopicCardAction],
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    loveWords: Seq[String],
  ): List[TopicCardAction] = {
    if (loveWords.isEmpty || actions.isEmpty) actions
    else {
      val restored = actions.map(restoreOldWords(_, batch, open, loveWords))
      val already = restored.flatMap(faceWords(_, loveWords)).toSet
      val pending = wordsIn(batch.map(_.text).mkString("\n"), loveWords).filterNot(already.contains)
      pending.foldLeft(restored) { (acc, word) =>
        val idx = bestActionIndex(word, acc, batch)
        acc.updated(idx, attachWord(acc(idx), word))
      }
    }
  }

  private def restoreOldWords(
    action: TopicCardAction,
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    loveWords: Seq[String],
  ): TopicCardAction =
    action match {
      case u: TopicCardAction.UpdateCard =>
        val old = open.find(_.id == u.id)
        val sources =
          relatedBatchTexts(u.participants, batch) ++
            old.toList.flatMap(c => List(c.title, c.summary))
        val (title, summary) = keepOnFace(u.title, u.summary, sources, loveWords)
        u.copy(title = title, summary = summary)
      case c: TopicCardAction.CreateCard =>
        val sources = relatedBatchTexts(c.participants, batch)
        val (title, summary) = keepOnFace(c.title, c.summary, sources, loveWords)
        c.copy(title = title, summary = summary)
    }

  private def faceWords(action: TopicCardAction, loveWords: Seq[String]): List[String] =
    action match {
      case u: TopicCardAction.UpdateCard => wordsIn(s"${u.title} ${u.summary}", loveWords)
      case c: TopicCardAction.CreateCard => wordsIn(s"${c.title} ${c.summary}", loveWords)
    }

  private def attachWord(action: TopicCardAction, word: String): TopicCardAction =
    action match {
      case u: TopicCardAction.UpdateCard =>
        val (_, summary) = keepOnFace(u.title, u.summary, Seq(word), Seq(word))
        u.copy(summary = summary)
      case c: TopicCardAction.CreateCard =>
        val (_, summary) = keepOnFace(c.title, c.summary, Seq(word), Seq(word))
        c.copy(summary = summary)
    }

  private def bestActionIndex(
    word: String,
    actions: List[TopicCardAction],
    batch: List[IncomingLine],
  ): Int = {
    val speakers = batch.filter(l => containsWord(l.text, word)).map(_.senderName.trim).filter(_.nonEmpty).toSet
    val scored = actions.zipWithIndex.map { case (action, idx) =>
      val people = actionParticipants(action)
      val overlap = people.count(speakers.contains)
      (idx, overlap)
    }
    val withPeople = scored.filter(_._2 > 0)
    val pool = if (withPeople.nonEmpty) withPeople else scored
    pool.maxBy { case (idx, overlap) => (overlap, idx) }._1
  }

  private def actionParticipants(action: TopicCardAction): List[String] =
    action match {
      case u: TopicCardAction.UpdateCard => u.participants.map(_.trim).filter(_.nonEmpty)
      case c: TopicCardAction.CreateCard => c.participants.map(_.trim).filter(_.nonEmpty)
    }

  private def relatedBatchTexts(
    participants: List[String],
    batch: List[IncomingLine],
  ): Seq[String] = {
    val names = participants.map(_.trim).filter(_.nonEmpty).toSet
    val related =
      if (names.isEmpty) batch
      else {
        val hit = batch.filter(l => names.contains(l.senderName.trim))
        if (hit.nonEmpty) hit else batch
      }
    related.map(_.text)
  }

  private def containsWord(text: String, word: String): Boolean =
    Option(text).getOrElse("").toLowerCase.contains(word.toLowerCase)

  private def appendWords(summary: String, words: List[String], summaryMax: Int): String = {
    val tag = words.mkString("、")
    val base = Option(summary).map(_.trim).getOrElse("")
    val joined = if (base.isEmpty) tag else s"$base（$tag）"
    if (joined.length <= summaryMax) joined
    else {
      val room = math.max(0, summaryMax - tag.length - 2)
      val clipped = base.take(room).trim
      if (clipped.isEmpty) tag.take(summaryMax)
      else s"$clipped（$tag）".take(summaryMax)
    }
  }
}
