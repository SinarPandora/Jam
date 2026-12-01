package o.lartifa.jam.llm

/**
 * 普通群聊按字数晚一点发。短句也有下限，长句封顶。
 */
object TypingDelay {
  val MinMs: Long = 400L

  def millis(text: String, charsPerSec: Double, maxMs: Int): Long = {
    val chars = Option(text).getOrElse("").length
    val rate = if (charsPerSec <= 0) 15.0 else charsPerSec
    val cap = math.max(MinMs, math.max(0, maxMs).toLong)
    val raw = math.round(chars * 1000.0 / rate)
    math.min(cap, math.max(MinMs, raw))
  }
}
