package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.llm.{ChatCurrentImages, ChatDebouncer}
import _root_.zio.{Ref, Task, UIO, ZIO}

/**
 * 按会话攒批旁听缓冲：清洗 CQ / 过滤水词，满批或停顿后冲刷。
 */
final class TopicCardBuffer(
  debouncer: ChatDebouncer = ChatDebouncer.shared,
  ref: Ref[Map[String, List[IncomingLine]]],
) {

  /**
   * @return 若已满批，返回待冲刷列表；否则返回空并调度空闲冲刷。
   */
  def offer(
    chatKey: String,
    line: IncomingLine,
    settings: TopicCardSettings,
    onIdleFlush: List[IncomingLine] => Task[Unit],
  ): UIO[List[IncomingLine]] = {
    val cleaned = TopicCardBuffer.cleanForMemory(line.text)
    if (!TopicCardBuffer.isSubstantive(cleaned)) ZIO.succeed(Nil)
    else {
      val item = line.copy(text = cleaned)
      val batchSize = math.max(1, settings.batchSize)
      ref
        .modify { m =>
          val next = m.getOrElse(chatKey, Nil) :+ item
          if (next.sizeIs >= batchSize) {
            (next, m - chatKey)
          } else {
            (Nil, m.updated(chatKey, next))
          }
        }
        .flatMap { flushed =>
          val key = TopicCardBuffer.flushKey(chatKey)
          if (flushed.nonEmpty) debouncer.cancel(key).as(flushed)
          else {
            val idle = math.max(0L, settings.batchIdleMs)
            debouncer
              .schedule(key, idle) {
                drain(chatKey).flatMap { lines =>
                  if (lines.isEmpty) ZIO.unit
                  else onIdleFlush(lines)
                }
              }
              .ignore
              .as(Nil)
          }
        }
    }
  }

  def drain(chatKey: String): UIO[List[IncomingLine]] =
    debouncer.cancel(TopicCardBuffer.flushKey(chatKey)) *>
      ref.modify { m =>
        val lines = m.getOrElse(chatKey, Nil)
        (lines, m - chatKey)
      }
}

object TopicCardBuffer {
  private val FaceOrMface =
    """\[CQ:(?:face|mface)[^\]]*\]""".r
  private val OtherCqStrip =
    """\[CQ:(?:record|video|file|poke|shake|music|share|json|xml|redbag)[^\]]*\]""".r
  private val WaterWords: Set[String] =
    Set(
      "哈哈", "草", "6", "？", "?", "嗯", "好", "哦", "啊", "呵", "嘿", "嗨",
      "ok", "OK", "Ok", "嗯嗯", "哈哈哈哈", "哈哈哈", "呵呵", "www", "emmm",
      "。", "！", "!", "…", "...",
    )

  def flushKey(chatKey: String): String = s"topic_card_flush:$chatKey"

  def make(debouncer: ChatDebouncer = ChatDebouncer.shared): UIO[TopicCardBuffer] =
    Ref.make(Map.empty[String, List[IncomingLine]]).map(new TopicCardBuffer(debouncer, _))

  lazy val shared: TopicCardBuffer =
    zio.Unsafe.unsafe { implicit u =>
      zio.Runtime.default.unsafe.run(make()).getOrThrowFiberFailure()
    }

  /**
   * 剥 CQ：普通图 → `[图片]`，表情/动画表情/face → `[表情]`，其它媒体码去掉。
   * 纯图/纯表情剥完后仍保留占位，便于话题卡留下发送人。
   */
  def cleanForMemory(raw: String): String = {
    val src = Option(raw).getOrElse("")
    if (src.isEmpty) ""
    else {
      val withImages = ChatCurrentImages.redactCqImages(src)
      val withFaces = FaceOrMface.replaceAllIn(withImages, "[表情]")
      val stripped = OtherCqStrip.replaceAllIn(withFaces, " ")
      stripped.replace('\n', ' ').replaceAll("\\s+", " ").trim
    }
  }

  def isSubstantive(cleaned: String): Boolean = {
    val t = Option(cleaned).map(_.trim).getOrElse("")
    if (t.isEmpty) false
    else if (t == "[图片]" || t == "[表情]") true
    else if (WaterWords.contains(t)) false
    else if (t.length <= 2 && t.forall(c => !Character.isLetterOrDigit(c))) false
    else true
  }
}
