package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.database.NetSenseTermRecord

/**
 * 网感近景注入与主人列表文案。
 */
object NetSensePromptFormatter {

  val DefaultHeader: String =
    "聊天里可能用到的黑话（仅作静默背景参考，没聊到不要主动炫耀）："

  def formatForPrompt(
    rows: Seq[NetSenseTermRecord],
    maxChars: Int = 360,
  ): String = {
    val usable = rows.filter(r => NetSenseMeaning.isUsable(r.meaning))
    if (usable.isEmpty) ""
    else {
      val lines = usable.map { r =>
        val usage = Option(r.usageHint).map(_.trim).filter(_.nonEmpty)
        usage match {
          case Some(u) => s"${r.term}：${r.meaning}（用法：$u）"
          case None    => s"${r.term}：${r.meaning}"
        }
      }
      clip(lines.mkString("\n"), math.max(40, maxChars))
    }
  }

  def formatList(rows: Seq[NetSenseTermRecord]): String =
    if (rows.isEmpty) "还没有词条"
    else
      rows
        .map { r =>
          val src = NetSenseSources.label(r.source)
          val conf = NetSenseConfidence.label(r.confidence)
          val aliasPart = {
            val aliases = NetSenseAliasCodec.decode(r.aliases)
            if (aliases.isEmpty) "" else s"；别名 ${aliases.mkString("、")}"
          }
          val relatedPart = {
            val related = NetSenseAliasCodec.decode(r.relatedTerms)
            if (related.isEmpty) "" else s"；关联 ${related.mkString("、")}"
          }
          val usagePart = {
            val u = Option(r.usageHint).map(_.trim).getOrElse("")
            if (u.isEmpty) "" else s"；用法：$u"
          }
          s"- ${r.term}：${r.meaning}（$src，可信度$conf$aliasPart$relatedPart$usagePart）"
        }
        .mkString("\n")

  private def clip(raw: String, max: Int): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.length <= max) t else t.take(max - 1) + "…"
  }
}
