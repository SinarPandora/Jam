package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.database.BotPreferenceRecord

/**
 * 喜好召回文本：裁判软信号与开口静默背景。
 */
object PreferencePromptFormatter {

  val DefaultHeader: String =
    "你对当前话题的个人偏好（仅作静默背景参考，没聊到不要主动提）："

  def formatForPrompt(
    matches: Seq[PreferenceMatch],
    maxChars: Int = 180,
  ): String = {
    val usable =
      matches.iterator
        .filter(m => PreferenceOrigins.normalizeOrigin(m.record.origin) != PreferenceOrigins.Innate)
        .take(2)
        .toList
    if (usable.isEmpty) ""
    else {
      val lines = usable.map { m =>
        val stance = PreferenceStance.label(m.stance)
        val reason = Option(m.record.reason).map(_.trim).filter(_.nonEmpty)
        reason match {
          case Some(r) => s"- ${m.record.topic}（$stance）：$r"
          case None    => s"- ${m.record.topic}（$stance）"
        }
      }
      clip(lines.mkString("\n"), math.max(40, maxChars))
    }
  }

  def formatJudgeHint(matches: Seq[PreferenceMatch]): String =
    matches.headOption
      .map(m => PreferenceStance.judgeLine(m.record.topic, m.stance))
      .getOrElse("")

  def formatList(groups: Map[String, List[BotPreferenceRecord]]): String = {
    def block(title: String, origin: String): String = {
      val rows = groups.getOrElse(origin, Nil)
      if (rows.isEmpty) s"$title：\n（暂无）"
      else {
        val lines = rows.map { r =>
          val stance = PreferenceStance.label(PreferenceStance.fromAxes(r.valence, r.engagement))
          val reason = Option(r.reason).map(_.trim).filter(_.nonEmpty).map(x => s"：$x").getOrElse("")
          s"- ${r.topic}（$stance）$reason"
        }
        s"$title：\n${lines.mkString("\n")}"
      }
    }
    List(
      block("天生底盘", PreferenceOrigins.Innate),
      block("主人锁定", PreferenceOrigins.Master),
      block("后天养成", PreferenceOrigins.Learned),
    ).mkString("\n")
  }

  private def clip(raw: String, max: Int): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.length <= max) t else t.take(max - 1) + "…"
  }
}
