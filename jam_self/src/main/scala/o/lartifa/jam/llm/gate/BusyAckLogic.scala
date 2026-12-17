package o.lartifa.jam.llm.gate

import o.lartifa.jam.llm.ChatFallbackService.ImmediateKind

/**
 * 忙碌短回：「怎么不说话」类对着她时只回忙，不开/不续叫醒窗。
 */
object BusyAckLogic {

  val DefaultAck: String = "我在忙呢"

  /** 起步收紧词表；须配合「对着她」。 */
  val DefaultPhrases: List[String] = List(
    "怎么不说话",
    "为什么不说话",
    "为何不说话",
    "咋不说话",
    "怎么哑巴",
    "怎么不吭声",
    "怎么不出声",
    "怎么不理人",
  )

  def ackText(settings: GateSettings): String = {
    val raw = Option(settings.busyAckText).map(_.trim).filter(_.nonEmpty)
    raw.getOrElse(DefaultAck)
  }

  def matchesBusyPhrase(text: String, settings: GateSettings): Boolean = {
    val t = Option(text).getOrElse("")
    settings.busyAckPhrases.iterator.exists { p =>
      val phrase = Option(p).map(_.trim).getOrElse("")
      phrase.nonEmpty && t.contains(phrase)
    }
  }

  /**
   * 是否对着她问「怎么不说话」：
   * - Direct（@ / 句首名 / 引用 Bot）直接算
   * - 否则须带第二人称「你…」且不能是第三人称「他/她怎么不说话」单独指别人
   */
  def isAddressedToHer(kind: ImmediateKind, text: String): Boolean = {
    if (kind == ImmediateKind.Direct) true
    else {
      val t = Option(text).getOrElse("").trim
      if (t.isEmpty) false
      else if (looksThirdPersonOnly(t)) false
      else hasSecondPersonAsk(t)
    }
  }

  def shouldBusyAck(
    kind: ImmediateKind,
    text: String,
    settings: GateSettings,
  ): Boolean =
    matchesBusyPhrase(text, settings) && isAddressedToHer(kind, text)

  private def looksThirdPersonOnly(t: String): Boolean = {
    val third = t.contains("他怎么") || t.contains("她怎么") ||
      t.contains("他为何") || t.contains("她为何") ||
      t.contains("他为什么") || t.contains("她为什么") ||
      t.contains("他咋") || t.contains("她咋")
    val second = t.contains("你")
    third && !second
  }

  private def hasSecondPersonAsk(t: String): Boolean =
    t.contains("你怎么") || t.contains("你为何") || t.contains("你为什么") ||
      t.contains("你咋") || t.startsWith("你")
}
