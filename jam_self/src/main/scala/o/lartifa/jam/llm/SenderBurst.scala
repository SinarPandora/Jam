package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 同一人连发：新的一句重置等待，窗口结束时把这一小段一次交出。
 * 第 2 句起可延长等待；别人接话可取消本群其他待触发批次。
 */
final class SenderBurst(debouncer: ChatDebouncer) {
  private val lock = new Object
  private var batches: Map[String, SenderBurst.Batch] = Map.empty

  def offer(
    key: String,
    firstDelayMs: Long,
    continueDelayMs: Long,
    maxWaitMs: Long,
    piece: SenderBurst.Piece,
    event: ChatMessage,
    isImmediate: Boolean = false,
    nowMs: Long = System.currentTimeMillis(),
  )(
    fire: (Vector[SenderBurst.Piece], ChatMessage, Boolean) => Task[Unit],
  ): Task[Unit] = {
    val gen = lock.synchronized {
      val prev = batches.getOrElse(
        key,
        SenderBurst.Batch(
          0L,
          Vector.empty,
          event,
          firstAtMs = nowMs,
          chatKey = chatKeyOf(key),
          isImmediate = false,
        ),
      )
      val firstAt = if (prev.pieces.isEmpty) nowMs else prev.firstAtMs
      val next = SenderBurst.Batch(
        gen = prev.gen + 1L,
        pieces = prev.pieces :+ piece,
        event = event,
        firstAtMs = firstAt,
        chatKey = chatKeyOf(key),
        isImmediate = prev.isImmediate || isImmediate,
      )
      batches = batches.updated(key, next)
      next.gen
    }
    val delay = lock.synchronized {
      batches.get(key) match {
        case Some(batch) if batch.gen == gen =>
          val elapsed = math.max(0L, nowMs - batch.firstAtMs)
          val base =
            if (batch.pieces.sizeIs <= 1) math.max(0L, firstDelayMs)
            else math.max(math.max(0L, firstDelayMs), math.max(0L, continueDelayMs))
          val cap = math.max(0L, maxWaitMs)
          if (cap <= 0L) base
          else math.max(0L, math.min(base, cap - elapsed))
        case _ => math.max(0L, firstDelayMs)
      }
    }
    debouncer.schedule(s"burst:$key", delay) {
      ZIO.suspendSucceed {
        val taken = lock.synchronized {
          batches.get(key) match {
            case Some(batch) if batch.gen == gen =>
              batches = batches.removed(key)
              Some(batch)
            case _ =>
              None
          }
        }
        taken match {
          case Some(batch) => fire(batch.pieces, batch.event, batch.isImmediate)
          case None        => ZIO.unit
        }
      }
    }
  }

  /** 兼容旧调用：固定窗口。 */
  def offer(key: String, delayMs: Long, piece: SenderBurst.Piece, event: ChatMessage)(
    fire: (Vector[SenderBurst.Piece], ChatMessage) => Task[Unit],
  ): Task[Unit] =
    offer(key, delayMs, delayMs, delayMs * 8, piece, event, isImmediate = false) { (pieces, last, _) =>
      fire(pieces, last)
    }

  def hasPending(key: String): Boolean =
    lock.synchronized(batches.contains(key))

  def cancel(key: String): Task[Unit] = {
    lock.synchronized {
      batches = batches.removed(key)
    }
    debouncer.cancel(s"burst:$key")
  }

  /**
   * 本群其他人类插话时：仅取消同群内除当前说话人以外的非立即连发批次，保留他人刚 @ 触发的极短起手批次。
   */
  def cancelOthersInChat(chatKey: String, speakerId: Long): Task[Unit] = {
    val prefix = s"$chatKey:"
    val selfKey = SenderBurst.key(chatKey, speakerId)
    val victims = lock.synchronized {
      val hit = batches.iterator
        .filter { case (k, batch) =>
          k != selfKey &&
          !batch.isImmediate &&
          (k.startsWith(prefix) || batch.chatKey == chatKey)
        }
        .map(_._1)
        .toList
      hit.foreach(k => batches = batches.removed(k))
      hit
    }
    ZIO.foreachDiscard(victims)(k => debouncer.cancel(s"burst:$k"))
  }

  private def chatKeyOf(burstKey: String): String = {
    val idx = burstKey.lastIndexOf(':')
    if (idx <= 0) burstKey else burstKey.substring(0, idx)
  }
}

object SenderBurst {
  final case class Piece(text: String, messageId: Long)
  final case class Batch(
    gen: Long,
    pieces: Vector[Piece],
    event: ChatMessage,
    firstAtMs: Long = 0L,
    chatKey: String = "",
    isImmediate: Boolean = false,
  )

  def key(chatKey: String, senderId: Long): String = s"$chatKey:$senderId"

  def join(pieces: Seq[Piece]): String =
    pieces.iterator
      .map(p => Option(p.text).getOrElse("").trim)
      .filter(_.nonEmpty)
      .mkString("\n")

  /**
   * 剥去对本机 Bot 的 @ 与角色名后，是否仍是极短起手呼唤。
   */
  def isShortImmediateHail(
    text: String,
    selfId: Long,
    characterName: String,
  ): Boolean = {
    var t = Option(text).getOrElse("").trim
    if (t.isEmpty) true
    else {
      if (selfId > 0) {
        t = t.replaceAll(s"""\\[CQ:at,(?:[^\\[\\]]*?,)?qq=$selfId(?:,[^\\]]*)?\\]""", " ")
      }
      val name = Option(characterName).map(_.trim).filter(_.nonEmpty).getOrElse("")
      if (name.nonEmpty) {
        t = t.replace("@" + name, " ")
        t = t.replace(name, " ")
      }
      t = t.replaceAll("""\s+""", "").trim
      // 展开后可能只剩孤立的 @
      t = t.replaceAll("""@+""", "").trim
      t.isEmpty || t.length <= 4
    }
  }
}
