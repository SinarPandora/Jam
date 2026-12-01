package o.lartifa.jam.llm

import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Task, ZIO}

/**
 * 同一人连发：新的一句重置等待，窗口结束时把这一小段一次交出。
 * 别人的句子用别的 key，不会重置这一批。
 */
final class SenderBurst(debouncer: ChatDebouncer) {
  private val lock = new Object
  private var batches: Map[String, SenderBurst.Batch] = Map.empty

  def offer(key: String, delayMs: Long, piece: SenderBurst.Piece, event: ChatMessage)(
    fire: (Vector[SenderBurst.Piece], ChatMessage) => Task[Unit],
  ): Task[Unit] = {
    val gen = lock.synchronized {
      val prev = batches.getOrElse(key, SenderBurst.Batch(0L, Vector.empty, event))
      val next = SenderBurst.Batch(prev.gen + 1L, prev.pieces :+ piece, event)
      batches = batches.updated(key, next)
      next.gen
    }
    debouncer.schedule(s"burst:$key", math.max(0L, delayMs)) {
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
          case Some(batch) => fire(batch.pieces, batch.event)
          case None        => ZIO.unit
        }
      }
    }
  }

  def cancel(key: String): Task[Unit] = {
    lock.synchronized {
      batches = batches.removed(key)
    }
    debouncer.cancel(s"burst:$key")
  }
}

object SenderBurst {
  final case class Piece(text: String, messageId: Long)
  final case class Batch(gen: Long, pieces: Vector[Piece], event: ChatMessage)

  def key(chatKey: String, senderId: Long): String = s"$chatKey:$senderId"

  def join(pieces: Seq[Piece]): String =
    pieces.iterator
      .map(p => Option(p.text).getOrElse("").trim)
      .filter(_.nonEmpty)
      .mkString("\n")
}
