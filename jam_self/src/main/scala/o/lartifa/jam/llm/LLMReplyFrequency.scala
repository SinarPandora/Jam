package o.lartifa.jam.llm

import java.util.concurrent.atomic.AtomicReference

/**
 * LLM 主动闲聊开口频率（0～100）运行时覆盖，供生物钟活跃时段临时调高并在结束时恢复。
 * 只影响大模型闲聊开口，不影响 SXDL 脚本与点名/@ 立刻回。
 */
object LLMReplyFrequency {
  private val overrideFreq = new AtomicReference[Option[Int]](None)

  def clamp(freq: Int): Int =
    math.max(0, math.min(100, freq))

  def setOverride(freq: Int): Unit =
    overrideFreq.set(Some(clamp(freq)))

  def clearOverride(): Unit =
    overrideFreq.set(None)

  def effective(configured: Int): Int =
    overrideFreq.get().getOrElse(clamp(configured))
}
