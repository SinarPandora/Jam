package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, PersonNoteRecord}
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.time.LocalDateTime
import zio.blocks.sql.*

/**
 * 人物轻记忆：按 senderId 读写短笔记（不搬 A_memorix）。
 */
class PersonNotesPool(transactor: TransactorZIO = BlocksSql.sharedTransactor) {

  def getNote(senderId: Long): Task[Option[String]] =
    transactor
      .connect {
        sql"""
          SELECT * FROM person_notes
          WHERE sender_id = $senderId
          LIMIT 1
        """.query[PersonNoteRecord]
      }
      .map(_.headOption.map(_.note).filter(_.trim.nonEmpty))

  def upsertNote(senderId: Long, note: String): Task[Unit] = {
    val trimmed = note.trim.take(2000)
    val now = LocalDateTime.now()
    if (trimmed.isEmpty) deleteNote(senderId)
    else
      getNote(senderId).flatMap {
        case Some(_) =>
          transactor.connect {
            sql"""
              UPDATE person_notes
              SET note = $trimmed, updated_at = $now
              WHERE sender_id = $senderId
            """.update
          }.unit
        case None =>
          transactor.connect {
            sql"""
              INSERT INTO person_notes (sender_id, note, updated_at)
              VALUES ($senderId, $trimmed, $now)
            """.update
          }.unit
      }
  }

  def deleteNote(senderId: Long): Task[Unit] =
    transactor
      .connect {
        sql"""
          DELETE FROM person_notes WHERE sender_id = $senderId
        """.update
      }
      .unit
}

object PersonNotesPool {
  val shared: PersonNotesPool = new PersonNotesPool()
}
