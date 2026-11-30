package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, EmojiSemanticRecord, EmojiVectorHit}
import o.lartifa.jam.onebot.cq.Cq
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.security.SecureRandom
import zio.blocks.sql.*

/**
 * 表情语义挑选：关键词命中，或 pgvector 余弦召回（Flyway V19）。
 * payload 可为 CQ 原文，或图片 URL / 本地路径（自动包成 Image CQ）。
 */
class SemanticEmojiPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
  random: SecureRandom = new SecureRandom(),
) {

  def add(
    keyword: String,
    payload: String,
    weight: Int = 1,
    embeddingLiteral: Option[String] = None,
  ): Task[Unit] = {
    val k = keyword.trim.take(40)
    val p = payload.trim.take(500)
    val w = math.max(1, weight)
    if (k.isEmpty || p.isEmpty) ZIO.unit
    else
      embeddingLiteral.filter(_.nonEmpty) match {
        case Some(vec) =>
          transactor.connect {
            sql"""
              INSERT INTO emoji_semantics (keyword, payload, weight, embedding)
              VALUES ($k, $p, $w, $vec::vector)
            """.update
          }.unit
        case None =>
          transactor.connect {
            sql"""
              INSERT INTO emoji_semantics (keyword, payload, weight)
              VALUES ($k, $p, $w)
            """.update
          }.unit
      }
  }

  def pickForText(text: String): Task[Option[String]] = {
    val blob = Option(text).getOrElse("")
    if (blob.isBlank) ZIO.succeed(None)
    else
      listAll().map { rows =>
        val hits = rows.filter(r => r.keyword.nonEmpty && blob.contains(r.keyword))
        if (hits.isEmpty) None
        else {
          val total = hits.map(_.weight).sum.max(1)
          var ticket = random.nextInt(total)
          val chosen = hits.find { r =>
            ticket -= r.weight
            ticket < 0
          }.getOrElse(hits.head)
          Some(toCq(chosen.payload))
        }
      }
  }

  /**
   * pgvector 余弦召回最近的一条表情；无命中返回 None。
   * @param queryLiteral `[0.1,0.2,...]`
   * @param maxDistance `1 - minScore`
   */
  def pickByVector(queryLiteral: String, maxDistance: Double): Task[Option[String]] = {
    if (queryLiteral.isBlank) ZIO.succeed(None)
    else
      transactor
        .connect {
          sql"""
            SELECT payload, (embedding <=> $queryLiteral::vector) AS distance
            FROM emoji_semantics
            WHERE embedding IS NOT NULL
              AND (embedding <=> $queryLiteral::vector) <= $maxDistance
            ORDER BY embedding <=> $queryLiteral::vector ASC, weight DESC
            LIMIT 1
          """.query[EmojiVectorHit]
        }
        .map(_.headOption.map(h => toCq(h.payload)))
  }

  private def listAll(): Task[Seq[EmojiSemanticRecord]] =
    transactor.connect {
      sql"""SELECT id, keyword, payload, weight FROM emoji_semantics""".query[EmojiSemanticRecord]
    }.map(_.toSeq)

  private def toCq(payload: String): String = {
    val p = payload.trim
    if (p.startsWith("[CQ:")) p
    else Cq.Image(p).toCq
  }
}

object SemanticEmojiPool {
  val shared: SemanticEmojiPool = new SemanticEmojiPool()
}
