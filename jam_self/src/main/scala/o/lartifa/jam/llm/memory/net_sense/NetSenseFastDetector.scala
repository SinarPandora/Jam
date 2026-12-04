package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.llm.JargonAutoLearn

/**
 * 快车道：明确短句教梗（复用 JargonAutoLearn 规则）。
 * 命中才异步写入；不调模型。
 */
object NetSenseFastDetector {

  def extract(text: String): Option[NetSenseDraft] =
    JargonAutoLearn.extract(text).map { learned =>
      NetSenseDraft(
        term = learned.term,
        meaning = learned.meaning,
        source = NetSenseSources.TaughtByUser,
      )
    }

  def shouldFastLane(text: String): Boolean = extract(text).isDefined
}
