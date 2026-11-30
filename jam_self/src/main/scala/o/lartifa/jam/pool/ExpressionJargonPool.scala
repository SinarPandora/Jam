package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, ChatExpressionRecord, ExpressionVectorHit, JargonTermRecord}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.security.SecureRandom
import zio.blocks.sql.*

/**
 * 表达习惯 / 黑话存储与采样（照 MaiBot 思路自写，不抄其实现）。
 * chat_type='' 且 chat_id=-1 表示全局。
 * 向量列依赖 Flyway V19 + pgvector；未写入 embedding 时仍可关键词/加权采样。
 */
class ExpressionJargonPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
  random: SecureRandom = new SecureRandom(),
) {

  def addExpression(
    chat: ChatInfo,
    situation: String,
    style: String,
    weight: Int = 1,
    embeddingLiteral: Option[String] = None,
  ): Task[Unit] = {
    val w = math.max(1, weight)
    val sit = situation.trim.take(200)
    val sty = style.trim.take(200)
    if (sit.isEmpty || sty.isEmpty) ZIO.unit
    else
      embeddingLiteral.filter(_.nonEmpty) match {
        case Some(vec) =>
          transactor.connect {
            sql"""
              INSERT INTO chat_expressions (chat_type, chat_id, situation, style, weight, embedding)
              VALUES (${chat.chatType}, ${chat.chatId}, $sit, $sty, $w, $vec::vector)
            """.update
          }.unit
        case None =>
          transactor.connect {
            sql"""
              INSERT INTO chat_expressions (chat_type, chat_id, situation, style, weight)
              VALUES (${chat.chatType}, ${chat.chatId}, $sit, $sty, $w)
            """.update
          }.unit
      }
  }

  def addJargon(chat: ChatInfo, term: String, meaning: String, weight: Int = 1): Task[Unit] = {
    val w = math.max(1, weight)
    val t = term.trim.take(80)
    val m = meaning.trim.take(200)
    if (t.isEmpty || m.isEmpty) ZIO.unit
    else
      transactor.connect {
        sql"""
          INSERT INTO jargon_terms (chat_type, chat_id, term, meaning, weight)
          VALUES (${chat.chatType}, ${chat.chatId}, $t, $m, $w)
        """.update
      }.unit
  }

  def listExpressions(chat: ChatInfo): Task[Seq[ChatExpressionRecord]] =
    transactor.connect {
      sql"""
        SELECT id, chat_type, chat_id, situation, style, weight FROM chat_expressions
        WHERE (chat_type = ${chat.chatType} AND chat_id = ${chat.chatId})
           OR (chat_type = ${""} AND chat_id = ${-1L})
      """.query[ChatExpressionRecord]
    }.map(_.toSeq)

  def listJargon(chat: ChatInfo): Task[Seq[JargonTermRecord]] =
    transactor.connect {
      sql"""
        SELECT * FROM jargon_terms
        WHERE (chat_type = ${chat.chatType} AND chat_id = ${chat.chatId})
           OR (chat_type = ${""} AND chat_id = ${-1L})
      """.query[JargonTermRecord]
    }.map(_.toSeq)

  /** 加权采样若干表达习惯，拼成注入文案 */
  def sampleExpressionHabits(chat: ChatInfo, limit: Int): Task[String] =
    listExpressions(chat).map { rows =>
      formatHabits(weightedSample(rows, math.max(0, limit), _.weight))
    }

  /**
   * pgvector 余弦召回：`<=>` 为距离，越小越近。
   * @param queryLiteral `[0.1,0.2,...]`
   * @param maxDistance `1 - minScore`
   */
  def sampleExpressionHabitsByVector(
    chat: ChatInfo,
    queryLiteral: String,
    limit: Int,
    maxDistance: Double,
  ): Task[String] = {
    if (limit <= 0 || queryLiteral.isBlank) ZIO.succeed("")
    else
      transactor
        .connect {
          sql"""
            SELECT situation, style, weight,
                   (embedding <=> $queryLiteral::vector) AS distance
            FROM chat_expressions
            WHERE embedding IS NOT NULL
              AND (
                (chat_type = ${chat.chatType} AND chat_id = ${chat.chatId})
                OR (chat_type = ${""} AND chat_id = ${-1L})
              )
              AND (embedding <=> $queryLiteral::vector) <= $maxDistance
            ORDER BY embedding <=> $queryLiteral::vector ASC, weight DESC
            LIMIT $limit
          """.query[ExpressionVectorHit]
        }
        .map(rows => formatHabits(rows.map(r => ChatExpressionRecord(0L, "", -1L, r.situation, r.style, r.weight))))
  }

  /** 在文本中命中的黑话 → 释义块 */
  def matchJargonHints(chat: ChatInfo, texts: Seq[String]): Task[String] =
    listJargon(chat).map { rows =>
      val blob = texts.mkString("\n")
      rows
        .filter(r => r.term.nonEmpty && blob.contains(r.term))
        .sortBy(-_.weight)
        .take(8)
        .map(r => s"${r.term}：${r.meaning}")
        .mkString("\n")
    }

  private def formatHabits(rows: Seq[ChatExpressionRecord]): String =
    rows
      .map(r => s"在「${r.situation}」时可以说成「${r.style}」")
      .mkString("\n")

  private def weightedSample[A](items: Seq[A], limit: Int, weightOf: A => Int): Seq[A] = {
    if (limit <= 0 || items.isEmpty) Nil
    else {
      val bag = scala.collection.mutable.ArrayBuffer.from(items)
      val out = scala.collection.mutable.ArrayBuffer.empty[A]
      while (out.size < limit && bag.nonEmpty) {
        val total = bag.map(weightOf).sum.max(1)
        var ticket = random.nextInt(total)
        val idx = bag.indexWhere { item =>
          ticket -= weightOf(item)
          ticket < 0
        }
        val pick = if (idx >= 0) idx else 0
        out += bag.remove(pick)
      }
      out.toSeq
    }
  }
}

object ExpressionJargonPool {
  val Global: ChatInfo = ChatInfo("", -1L)
  val shared: ExpressionJargonPool = new ExpressionJargonPool()
}
