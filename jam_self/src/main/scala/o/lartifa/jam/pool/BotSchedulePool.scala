package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, BotScheduleRecord}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.time.LocalDateTime
import zio.blocks.sql.*

/**
 * 轻量日程：写入 / 拉取到期 / 标记完成。
 */
class BotSchedulePool(transactor: TransactorZIO = BlocksSql.sharedTransactor) {

  def schedule(chat: ChatInfo, dueAt: LocalDateTime, message: String): Task[Long] = {
    val msg = message.trim.take(500)
    val now = LocalDateTime.now()
    if (msg.isEmpty) ZIO.succeed(-1L)
    else
      transactor
        .connect {
          sql"""
            INSERT INTO bot_schedules (chat_type, chat_id, due_at, message, status, created_at)
            VALUES (${chat.chatType}, ${chat.chatId}, $dueAt, $msg, ${"pending"}, $now)
          """.update
        }
        .flatMap { _ =>
          transactor.connect {
            sql"""
              SELECT * FROM bot_schedules
              WHERE chat_type = ${chat.chatType} AND chat_id = ${chat.chatId}
                AND message = $msg AND status = ${"pending"}
              ORDER BY id DESC
              LIMIT 1
            """.query[BotScheduleRecord]
          }.map(_.headOption.map(_.id).getOrElse(-1L))
        }
  }

  def listPending(chat: ChatInfo, limit: Int = 20): Task[Seq[BotScheduleRecord]] = {
    val lim = SqlLiteral(math.max(1, limit).toString)
    transactor.connect {
      sql"""
        SELECT * FROM bot_schedules
        WHERE status = ${"pending"}
          AND chat_type = ${chat.chatType} AND chat_id = ${chat.chatId}
        ORDER BY due_at ASC
        LIMIT $lim
      """.query[BotScheduleRecord]
    }.map(_.toSeq)
  }

  def duePending(now: LocalDateTime = LocalDateTime.now(), limit: Int = 50): Task[Seq[BotScheduleRecord]] = {
    val lim = SqlLiteral(math.max(1, limit).toString)
    transactor.connect {
      sql"""
        SELECT * FROM bot_schedules
        WHERE status = ${"pending"} AND due_at <= $now
        ORDER BY due_at ASC
        LIMIT $lim
      """.query[BotScheduleRecord]
    }.map(_.toSeq)
  }

  def markDone(id: Long): Task[Unit] =
    transactor.connect {
      sql"""
        UPDATE bot_schedules SET status = ${"done"} WHERE id = $id
      """.update
    }.unit

  def cancel(id: Long): Task[Unit] =
    transactor.connect {
      sql"""
        UPDATE bot_schedules SET status = ${"cancelled"} WHERE id = $id AND status = ${"pending"}
      """.update
    }.unit
}

object BotSchedulePool {
  val shared: BotSchedulePool = new BotSchedulePool()
}
