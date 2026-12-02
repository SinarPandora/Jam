package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, PersonNoteFactRecord, PersonNoteRecord, PersonNoteSuppressionRecord}
import o.lartifa.jam.llm.{PersonMemoryMerge, PersonNoteKinds, PersonNoteLifecycle}
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import zio.blocks.sql.*

/**
 * 人物轻记忆：按 senderId 读写结构化条目，并维护抑制墓碑与整本缓存。
 */
class PersonNotesPool(transactor: TransactorZIO = BlocksSql.sharedTransactor) {

  def getNote(senderId: Long): Task[Option[String]] =
    for {
      _ <- ensureMigrated(senderId)
      facts <- listFacts(senderId)
    } yield {
      val text = PersonMemoryMerge.formatForPrompt(facts.map(f => f.kind -> f.content))
      Option(text).map(_.trim).filter(_.nonEmpty)
    }

  def listFacts(senderId: Long): Task[List[PersonNoteFactRecord]] =
    transactor
      .connect {
        sql"""
          SELECT * FROM person_note_facts
          WHERE sender_id = $senderId
          ORDER BY id ASC
        """.query[PersonNoteFactRecord]
      }
      .map(_.toList)

  def listAllFacts: Task[List[PersonNoteFactRecord]] =
    transactor
      .connect {
        sql"""
          SELECT * FROM person_note_facts
          ORDER BY sender_id ASC, id ASC
        """.query[PersonNoteFactRecord]
      }
      .map(_.toList)

  /**
   * 折叠某一说话人的近义/全等重复条目；被折叠的进退役+墓碑。
   * @return 删掉的条数
   */
  def collapseNearDuplicatesForSender(
    senderId: Long,
    suppressTtlMs: Long,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] =
    for {
      facts <- listFacts(senderId)
      views = facts.map { f =>
        PersonNoteLifecycle.FactView(f.id, f.content, f.kind, f.source, f.lastConfirmedAt)
      }
      collapsed = PersonNoteLifecycle.collapseNearDuplicates(views)
      n = collapsed.dropped.size
      _ <-
        if (n == 0) ZIO.unit
        else
          applyLifecycleResult(
            senderId,
            PersonNoteLifecycle.ApplyResult(
              kept = collapsed.kept,
              retired = collapsed.dropped,
              confirmedIds = Set.empty,
            ),
            suppressTtlMs,
            now,
          )
    } yield n

  /** 启动或运维：折叠库内全部说话人的重复人物笔记。 */
  def collapseAllNearDuplicates(suppressTtlMs: Long): Task[Int] =
    listAllFacts.flatMap { all =>
      val senders = all.map(_.senderId).distinct
      ZIO
        .foldLeft(senders)(0) { (acc, senderId) =>
          collapseNearDuplicatesForSender(senderId, suppressTtlMs).map(acc + _)
        }
    }

  def activeSuppressNeedles(senderId: Long, now: LocalDateTime = LocalDateTime.now()): Task[List[String]] =
    transactor
      .connect {
        sql"""
          SELECT * FROM person_note_suppressions
          WHERE sender_id = $senderId AND expires_at > $now
          ORDER BY id ASC
        """.query[PersonNoteSuppressionRecord]
      }
      .map(_.map(_.needle).map(_.trim).filter(_.nonEmpty).toList)

  def upsertNote(senderId: Long, note: String): Task[Unit] = {
    val trimmed = note.trim.take(2000)
    val now = LocalDateTime.now()
    if (trimmed.isEmpty) deleteNote(senderId)
    else {
      val kind = PersonNoteKinds.guessKindForMaster(trimmed)
      for {
        _ <- deleteAllFacts(senderId)
        _ <- insertFact(senderId, trimmed, kind, PersonNoteKinds.SourceMaster, now)
        _ <- writeBlobCache(senderId, PersonMemoryMerge.formatForPrompt(List(kind -> trimmed)), now)
      } yield ()
    }
  }

  def addMasterFact(senderId: Long, content: String): Task[Unit] = {
    val trimmed = content.trim.take(200)
    if (trimmed.isEmpty) ZIO.unit
    else {
      val now = LocalDateTime.now()
      val kind = PersonNoteKinds.guessKindForMaster(trimmed)
      for {
        _ <- ensureMigrated(senderId)
        _ <- insertFact(senderId, trimmed, kind, PersonNoteKinds.SourceMaster, now)
        _ <- refreshBlobCache(senderId)
      } yield ()
    }
  }

  def deleteNote(senderId: Long): Task[Unit] =
    for {
      _ <- deleteAllFacts(senderId)
      _ <- deleteBlob(senderId)
    } yield ()

  /**
   * 按关键词删除匹配条目并写入墓碑。
   * @return 被删掉的 content 列表
   */
  def deleteByKeyword(
    senderId: Long,
    keyword: String,
    suppressTtlMs: Long,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[String]] = {
    val key = keyword.trim
    if (key.isEmpty) ZIO.succeed(Nil)
    else
      for {
        _ <- ensureMigrated(senderId)
        facts <- listFacts(senderId)
        hit = facts.filter(f => f.content.contains(key))
        _ <- ZIO.foreachDiscard(hit)(f => deleteFactById(f.id))
        _ <-
          if (hit.isEmpty) ZIO.unit
          else addSuppression(senderId, key, suppressTtlMs, now)
        _ <- refreshBlobCache(senderId)
      } yield hit.map(_.content)
  }

  def addSuppression(
    senderId: Long,
    needle: String,
    ttlMs: Long,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val n = PersonNoteLifecycle.normalizeNeedle(needle)
    if (n.isEmpty) ZIO.unit
    else {
      val expires =
        if (ttlMs <= 0) now.plus(60, ChronoUnit.DAYS)
        else now.plus(ttlMs, ChronoUnit.MILLIS)
      transactor
        .connect {
          sql"""
            INSERT INTO person_note_suppressions (sender_id, needle, created_at, expires_at)
            VALUES ($senderId, $n, $now, $expires)
          """.update
        }
        .unit
    }
  }

  def replaceFacts(
    senderId: Long,
    facts: List[PersonMemoryMerge.DraftFact],
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] =
    for {
      _ <- deleteAllFacts(senderId)
      _ <- ZIO.foreachDiscard(facts) { d =>
        insertFact(senderId, d.content, d.kind, d.source, now)
      }
      _ <- refreshBlobCache(senderId)
    } yield ()

  /**
   * 用 lifecycle 结果写回：删除 retired，更新/插入 kept。
   * kept 中 id>0 的更新 last_confirmed / kind / source / content；id==0 的插入。
   */
  def applyLifecycleResult(
    senderId: Long,
    result: PersonNoteLifecycle.ApplyResult,
    suppressTtlMs: Long,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val retiredIds = result.retired.map(_.id).filter(_ > 0).toSet
    val keptIds = result.kept.map(_.id).filter(_ > 0).toSet
    for {
      existing <- listFacts(senderId)
      _ <- ZIO.foreachDiscard(result.retired) { f =>
        (if (f.id > 0) deleteFactById(f.id) else ZIO.unit) *>
          addSuppression(senderId, f.content.take(40), suppressTtlMs, now)
      }
      _ <- ZIO.foreachDiscard(existing.filter(f => !keptIds.contains(f.id) && !retiredIds.contains(f.id))) { f =>
        deleteFactById(f.id)
      }
      _ <- ZIO.foreachDiscard(result.kept) { f =>
        if (f.id > 0) updateFact(f.id, f.content, f.kind, f.source, f.lastConfirmedAt, now)
        else insertFact(senderId, f.content, f.kind, f.source, f.lastConfirmedAt)
      }
      _ <- refreshBlobCache(senderId)
    } yield ()
  }

  /** 旧整本非空且尚无条目时，按行拆成 preference。 */
  def ensureMigrated(senderId: Long, now: LocalDateTime = LocalDateTime.now()): Task[Unit] =
    for {
      facts <- listFacts(senderId)
      _ <-
        if (facts.nonEmpty) ZIO.unit
        else
          readBlob(senderId).flatMap {
            case None => ZIO.unit
            case Some(blob) =>
              val drafts = PersonMemoryMerge.splitBlobToDrafts(blob)
              if (drafts.isEmpty) ZIO.unit
              else
                ZIO.foreachDiscard(drafts) { d =>
                  insertFact(senderId, d.content, d.kind, d.source, now)
                } *> refreshBlobCache(senderId)
          }
    } yield ()

  private def readBlob(senderId: Long): Task[Option[String]] =
    transactor
      .connect {
        sql"""
          SELECT * FROM person_notes
          WHERE sender_id = $senderId
          LIMIT 1
        """.query[PersonNoteRecord]
      }
      .map(_.headOption.map(_.note).filter(_.trim.nonEmpty))

  private def writeBlobCache(senderId: Long, note: String, now: LocalDateTime): Task[Unit] = {
    val trimmed = note.trim.take(2000)
    if (trimmed.isEmpty) deleteBlob(senderId)
    else
      readBlob(senderId).flatMap {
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

  private def refreshBlobCache(senderId: Long): Task[Unit] =
    listFacts(senderId).flatMap { facts =>
      val text = PersonMemoryMerge.formatForPrompt(facts.map(f => f.kind -> f.content))
      writeBlobCache(senderId, text, LocalDateTime.now())
    }

  private def deleteBlob(senderId: Long): Task[Unit] =
    transactor
      .connect {
        sql"""
          DELETE FROM person_notes WHERE sender_id = $senderId
        """.update
      }
      .unit

  private def deleteAllFacts(senderId: Long): Task[Unit] =
    transactor
      .connect {
        sql"""
          DELETE FROM person_note_facts WHERE sender_id = $senderId
        """.update
      }
      .unit

  private def deleteFactById(id: Long): Task[Unit] =
    transactor
      .connect {
        sql"""
          DELETE FROM person_note_facts WHERE id = $id
        """.update
      }
      .unit

  private def insertFact(
    senderId: Long,
    content: String,
    kind: String,
    source: String,
    confirmedAt: LocalDateTime,
  ): Task[Unit] = {
    val c = content.trim.take(200)
    if (c.isEmpty) ZIO.unit
    else {
      val k = PersonNoteKinds.normalizeKind(kind)
      val s = PersonNoteKinds.normalizeSource(source)
      val now = LocalDateTime.now()
      transactor
        .connect {
          sql"""
            INSERT INTO person_note_facts
              (sender_id, content, kind, source, last_confirmed_at, created_at, updated_at)
            VALUES
              ($senderId, $c, $k, $s, $confirmedAt, $now, $now)
          """.update
        }
        .unit
    }
  }

  private def updateFact(
    id: Long,
    content: String,
    kind: String,
    source: String,
    confirmedAt: LocalDateTime,
    now: LocalDateTime,
  ): Task[Unit] = {
    val c = content.trim.take(200)
    val k = PersonNoteKinds.normalizeKind(kind)
    val s = PersonNoteKinds.normalizeSource(source)
    transactor
      .connect {
        sql"""
          UPDATE person_note_facts
          SET content = $c, kind = $k, source = $s,
              last_confirmed_at = $confirmedAt, updated_at = $now
          WHERE id = $id
        """.update
      }
      .unit
  }
}

object PersonNotesPool {
  val shared: PersonNotesPool = new PersonNotesPool()
}
