package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.llm.JargonAutoLearn

/**
 * 快车道触发：
 * 1. 免费短句规则（`X就是Y`）直接秒存；
 * 2. 较长自然语言命中教梗/解释信号词时，才放行去调一次便宜 reflect 抽词，避免普通闲聊误烧。
 */
object NetSenseFastDetector {

  private val CqPattern = """\[CQ:[^\]]*\]""".r

  val DefaultReflectSignals: List[String] = List(
    "这个梗",
    "的梗",
    "梗是",
    "由来",
    "源自",
    "起源",
    "意思是",
    "指的是",
    "连着用",
    "连一起用",
    "搭配用",
    "的时候可以提",
    "的时候可以用",
    "记住这个",
    "记一下这个",
    "拆分成",
    "拆成了",
    "打成了",
    "笔误",
    "错别字",
    "例如：",
    "例如:",
    "比如：",
    "比如:",
  )

  private val MinReflectChars = 10
  private val MaxReflectChars = 600

  def extract(text: String): Option[NetSenseDraft] =
    JargonAutoLearn.extract(text).map { learned =>
      NetSenseDraft(
        term = learned.term,
        meaning = learned.meaning,
        source = NetSenseSources.TaughtByUser,
      )
    }

  def stripCq(text: String): String =
    CqPattern.replaceAllIn(Option(text).getOrElse(""), " ").replaceAll("""\s+""", " ").trim

  def shouldReflectFastLane(text: String, extraSignals: List[String] = Nil): Boolean = {
    if (extract(text).isDefined) false
    else {
      val clean = stripCq(text)
      if (clean.length < MinReflectChars || clean.length > MaxReflectChars) false
      else {
        val signals =
          if (extraSignals.isEmpty) DefaultReflectSignals
          else (DefaultReflectSignals ++ extraSignals.map(_.trim).filter(_.nonEmpty)).distinct
        signals.exists(clean.contains)
      }
    }
  }

  def shouldFastLane(text: String, extraSignals: List[String] = Nil): Boolean =
    extract(text).isDefined || shouldReflectFastLane(text, extraSignals)
}
