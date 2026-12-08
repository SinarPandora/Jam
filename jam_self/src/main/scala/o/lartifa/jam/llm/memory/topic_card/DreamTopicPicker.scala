package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.llm.memory.preference.PreferenceStance
import o.lartifa.jam.llm.memory.preference.PreferenceStance.{Curious, Love}
import o.lartifa.jam.model.ChatInfo

/**
 * 就寝推梦选题纯逻辑：过滤讨厌/无感/无匹配，按喜欢>好奇、喜好分、本日热度排序，截断。
 */
object DreamTopicPicker {

  final case class ScoredTopic(
    chat: ChatInfo,
    cardId: Long,
    title: String,
    summary: String,
    stance: PreferenceStance,
    preferenceScore: Double,
    byKeyword: Boolean,
    dayHeat: Int,
  ) {
    def toDreamLine: String = {
      val head = Option(title).map(_.trim).filter(_.nonEmpty).getOrElse("一段闲聊")
      val body = Option(summary).map(_.trim).filter(_.nonEmpty).getOrElse("")
      val chatLabel = s"${chat.chatType}_${chat.chatId}"
      if (body.isEmpty) s"$chatLabel：$head"
      else s"$chatLabel：$head — ${body.take(80)}"
    }
  }

  private val StanceRank: Map[PreferenceStance, Int] = Map(Love -> 0, Curious -> 1)

  /** 只留喜欢/好奇；再排序截断。 */
  def select(candidates: Seq[ScoredTopic], maxTopics: Int): List[ScoredTopic] = {
    val limit = math.max(0, maxTopics)
    if (limit == 0) Nil
    else
      candidates
        .iterator
        .filter(c => c.stance == Love || c.stance == Curious)
        .toList
        .sortBy { c =>
          (
            StanceRank.getOrElse(c.stance, 9),
            if (c.byKeyword) 0 else 1,
            -c.preferenceScore,
            -c.dayHeat,
            c.cardId,
          )
        }
        .take(limit)
  }
}
