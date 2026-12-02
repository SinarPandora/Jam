package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, ChatTopicCardHit, ChatTopicCardRecord}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import zio.blocks.sql.*

/**
 * 群话题卡持久层：时间段直查、向量召回、主人查删。
 */
class ChatTopicCardPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
) {

  def listRecentForMerge(
    chat: ChatInfo,
    since: LocalDateTime,
    limit: Int,
  ): Task[Seq[ChatTopicCardRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, title, summary, participants,
                   message_count, first_msg_id, last_msg_id,
                   started_at, last_active_at, updated_at
            FROM chat_topic_cards
            WHERE chat_type = $chatType
              AND chat_id = $chatId
              AND last_active_at >= $since
            ORDER BY last_active_at DESC, id DESC
            LIMIT $lim
          """.query[ChatTopicCardRecord]
        }
        .map(_.toSeq)
    }
  }

  def listByTimeRange(
    chat: ChatInfo,
    start: LocalDateTime,
    end: LocalDateTime,
    limit: Int,
  ): Task[Seq[ChatTopicCardRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, title, summary, participants,
                   message_count, first_msg_id, last_msg_id,
                   started_at, last_active_at, updated_at
            FROM chat_topic_cards
            WHERE chat_type = $chatType
              AND chat_id = $chatId
              AND last_active_at >= $start
              AND started_at <= $end
            ORDER BY started_at ASC, id ASC
            LIMIT $lim
          """.query[ChatTopicCardRecord]
        }
        .map(_.toSeq)
    }
  }

  /**
   * pgvector 余弦召回：`<=>` 为距离，越小越近。
   * @param maxDistance `1 - minScore`
   */
  def recallByVector(
    chat: ChatInfo,
    queryLiteral: String,
    limit: Int,
    maxDistance: Double,
  ): Task[Seq[ChatTopicCardHit]] = {
    val n = math.max(0, limit)
    if (n == 0 || queryLiteral.isBlank) ZIO.succeed(Nil)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, title, summary, participants,
                   message_count, first_msg_id, last_msg_id,
                   started_at, last_active_at, updated_at,
                   (embedding <=> $queryLiteral::vector) AS distance
            FROM chat_topic_cards
            WHERE chat_type = $chatType
              AND chat_id = $chatId
              AND embedding IS NOT NULL
              AND (embedding <=> $queryLiteral::vector) <= $maxDistance
            ORDER BY embedding <=> $queryLiteral::vector ASC
            LIMIT $lim
          """.query[ChatTopicCardHit]
        }
        .map(_.toSeq)
    }
  }

  def insertCard(
    chat: ChatInfo,
    title: String,
    summary: String,
    participants: String,
    messageCount: Int,
    firstMsgId: Long,
    lastMsgId: Long,
    embeddingLiteral: Option[String],
    startedAt: LocalDateTime,
    lastActiveAt: LocalDateTime,
  ): Task[Long] = {
    val chatType = chat.chatType
    val chatId = chat.chatId
    val t = title.trim.take(120)
    val s = summary.trim.take(2000)
    val p = participants.trim.take(500)
    val mc = math.max(1, messageCount)
    val now = LocalDateTime.now()
    if (t.isEmpty || s.isEmpty) ZIO.succeed(0L)
    else
      embeddingLiteral.filter(_.nonEmpty) match {
        case Some(vec) =>
          transactor
            .connect {
              sql"""
                INSERT INTO chat_topic_cards (
                  chat_type, chat_id, title, summary, participants, message_count,
                  first_msg_id, last_msg_id, embedding, started_at, last_active_at, updated_at
                ) VALUES (
                  $chatType, $chatId, $t, $s, $p, $mc,
                  $firstMsgId, $lastMsgId, $vec::vector, $startedAt, $lastActiveAt, $now
                )
              """.update
            }
            .flatMap(_ => latestId(chat))
        case None =>
          transactor
            .connect {
              sql"""
                INSERT INTO chat_topic_cards (
                  chat_type, chat_id, title, summary, participants, message_count,
                  first_msg_id, last_msg_id, started_at, last_active_at, updated_at
                ) VALUES (
                  $chatType, $chatId, $t, $s, $p, $mc,
                  $firstMsgId, $lastMsgId, $startedAt, $lastActiveAt, $now
                )
              """.update
            }
            .flatMap(_ => latestId(chat))
      }
  }

  def updateCard(
    chat: ChatInfo,
    id: Long,
    title: String,
    summary: String,
    participants: String,
    messageCount: Int,
    lastMsgId: Long,
    embeddingLiteral: Option[String],
    lastActiveAt: LocalDateTime,
  ): Task[Boolean] = {
    val chatType = chat.chatType
    val chatId = chat.chatId
    val t = title.trim.take(120)
    val s = summary.trim.take(2000)
    val p = participants.trim.take(500)
    val mc = math.max(1, messageCount)
    val now = LocalDateTime.now()
    if (id <= 0 || t.isEmpty || s.isEmpty) ZIO.succeed(false)
    else
      embeddingLiteral.filter(_.nonEmpty) match {
        case Some(vec) =>
          transactor
            .connect {
              sql"""
                UPDATE chat_topic_cards
                SET title = $t,
                    summary = $s,
                    participants = $p,
                    message_count = $mc,
                    last_msg_id = $lastMsgId,
                    embedding = $vec::vector,
                    last_active_at = $lastActiveAt,
                    updated_at = $now
                WHERE id = $id
                  AND chat_type = $chatType
                  AND chat_id = $chatId
              """.update
            }
            .map(_ > 0)
        case None =>
          transactor
            .connect {
              sql"""
                UPDATE chat_topic_cards
                SET title = $t,
                    summary = $s,
                    participants = $p,
                    message_count = $mc,
                    last_msg_id = $lastMsgId,
                    last_active_at = $lastActiveAt,
                    updated_at = $now
                WHERE id = $id
                  AND chat_type = $chatType
                  AND chat_id = $chatId
              """.update
            }
            .map(_ > 0)
      }
  }

  def listLatest(chat: ChatInfo, limit: Int): Task[Seq[ChatTopicCardRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, title, summary, participants,
                   message_count, first_msg_id, last_msg_id,
                   started_at, last_active_at, updated_at
            FROM chat_topic_cards
            WHERE chat_type = $chatType AND chat_id = $chatId
            ORDER BY last_active_at DESC, id DESC
            LIMIT $lim
          """.query[ChatTopicCardRecord]
        }
        .map(_.toSeq)
    }
  }

  def deleteById(chat: ChatInfo, id: Long): Task[Boolean] = {
    if (id <= 0) ZIO.succeed(false)
    else {
      val chatType = chat.chatType
      val chatId = chat.chatId
      transactor
        .connect {
          sql"""
            DELETE FROM chat_topic_cards
            WHERE id = $id AND chat_type = $chatType AND chat_id = $chatId
          """.update
        }
        .map(_ > 0)
    }
  }

  def clearChat(chat: ChatInfo): Task[Int] = {
    val chatType = chat.chatType
    val chatId = chat.chatId
    transactor
      .connect {
        sql"""
          DELETE FROM chat_topic_cards
          WHERE chat_type = $chatType AND chat_id = $chatId
        """.update
      }
  }

  private def latestId(chat: ChatInfo): Task[Long] = {
    val chatType = chat.chatType
    val chatId = chat.chatId
    val lim = SqlLiteral("1")
    transactor
      .connect {
        sql"""
          SELECT id, chat_type, chat_id, title, summary, participants,
                 message_count, first_msg_id, last_msg_id,
                 started_at, last_active_at, updated_at
          FROM chat_topic_cards
          WHERE chat_type = $chatType AND chat_id = $chatId
          ORDER BY id DESC
          LIMIT $lim
        """.query[ChatTopicCardRecord]
      }
      .map(_.headOption.map(_.id).getOrElse(0L))
  }
}

object ChatTopicCardPool {
  lazy val shared: ChatTopicCardPool = new ChatTopicCardPool()
}
