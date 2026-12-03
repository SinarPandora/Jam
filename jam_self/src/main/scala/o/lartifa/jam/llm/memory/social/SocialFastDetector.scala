package o.lartifa.jam.llm.memory.social

/**
 * 快车道触发：明确自报家门 / 忌口雷点 / 要求忘掉。
 * 命中才额外花 reflect 额度；否则只走旁听慢车道。
 */
object SocialFastDetector {

  private val AddressHints =
    List("叫我", "别叫我", "请叫我", "以后叫我", "可以叫我", "不要叫我")
  private val PreferenceHints =
    List("我不吃", "我最讨厌", "我讨厌", "我超喜欢", "我喜欢吃", "别给我", "我对")
  private val ForgetHints =
    List("忘掉", "别再提", "不要再提", "别记", "忘记刚才", "当我没说")

  def shouldFastLane(text: String): Boolean = {
    val t = Option(text).map(_.trim).getOrElse("")
    if (t.isEmpty) false
    else
      AddressHints.exists(t.contains) ||
      PreferenceHints.exists(t.contains) ||
      ForgetHints.exists(t.contains)
  }
}
