package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, ChatEventSummaryRecord}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.time.LocalDateTime
import zio.blocks.sql.*

/**
 * 会话事件摘要表：写入短摘要，按会话取最近几条。
 */
class ChatEventSummaryPool(transactor: TransactorZIO = BlocksSql.sharedTransactor) {

  def insertSummary(chat: ChatInfo, summary: String, retainMax: Int = 40): Task[Unit] = {
    val trimmed = summary.trim.take(1000)
    if (trimmed.isEmpty) ZIO.unit
    else {
      val now = LocalDateTime.now()
      val chatType = chat.chatType
      val chatId = chat.chatId
      for {
        _ <- transactor
          .connect {
            sql"""
              INSERT INTO chat_event_summaries (chat_type, chat_id, summary, created_at)
              VALUES ($chatType, $chatId, $trimmed, $now)
            """.update
          }
          .unit
        _ <- trimToRecent(chat, retainMax)
      } yield ()
    }
  }

  /** 每个会话只留最近 K 条，多的硬删。 */
  def trimToRecent(chat: ChatInfo, retainMax: Int): Task[Unit] = {
    val k = math.max(0, retainMax)
    if (k <= 0) ZIO.unit
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      val lim = SqlLiteral(k.toString)
      transactor
        .connect {
          sql"""
            DELETE FROM chat_event_summaries
            WHERE chat_type = $chatType
              AND chat_id = $chatId
              AND id NOT IN (
                SELECT id FROM (
                  SELECT id
                  FROM chat_event_summaries
                  WHERE chat_type = $chatType AND chat_id = $chatId
                  ORDER BY created_at DESC, id DESC
                  LIMIT $lim
                ) kept
              )
          """.update
        }
        .unit
    }
  }

  def recentSummaries(chat: ChatInfo, limit: Int): Task[List[String]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      // H2 / 部分驱动不接受 LIMIT 绑定参数
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT * FROM chat_event_summaries
            WHERE chat_type = $chatType AND chat_id = $chatId
            ORDER BY created_at DESC
            LIMIT $lim
          """.query[ChatEventSummaryRecord]
        }
        .map(_.map(_.summary).filter(_.trim.nonEmpty).toList)
    }
  }

  def formatForPrompt(summariesNewestFirst: List[String]): String =
    summariesNewestFirst.reverse
      .map(_.trim)
      .filter(_.nonEmpty)
      .zipWithIndex
      .map { case (s, i) => s"${i + 1}. $s" }
      .mkString("\n")
}

object ChatEventSummaryPool {
  val shared: ChatEventSummaryPool = new ChatEventSummaryPool()
}
