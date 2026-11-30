package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, EmojiSemanticRecord}
import o.lartifa.jam.onebot.cq.Cq
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import java.security.SecureRandom
import zio.blocks.sql.*

/**
 * 按关键词语义挑选表情（自写轻量版，非 MaiBot 向量表情）。
 * payload 可为 CQ 原文，或图片 URL / 本地路径（自动包成 Image CQ）。
 */
class SemanticEmojiPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
  random: SecureRandom = new SecureRandom(),
) {

  def add(keyword: String, payload: String, weight: Int = 1): Task[Unit] = {
    val k = keyword.trim.take(40)
    val p = payload.trim.take(500)
    val w = math.max(1, weight)
    if (k.isEmpty || p.isEmpty) ZIO.unit
    else
      transactor.connect {
        sql"""
          INSERT INTO emoji_semantics (keyword, payload, weight)
          VALUES ($k, $p, $w)
        """.update
      }.unit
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

  private def listAll(): Task[Seq[EmojiSemanticRecord]] =
    transactor.connect {
      sql"""SELECT * FROM emoji_semantics""".query[EmojiSemanticRecord]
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
