package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, PersonaFactHit}
import zio.blocks.sql.zio.TransactorZIO
import zio.{Task, ZIO}

import zio.blocks.sql.*

/**
 * 角色详细设定向量库（全局，非会话）。
 * 文本来自「2. 详细设定.txt」，!R / 启动时重嵌入；回复时按余弦紧召回。
 */
class PersonaFactsPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
) {

  def clearAll(): Task[Unit] =
    transactor.connect {
      sql"DELETE FROM persona_facts".update
    }.unit

  def replaceAll(facts: Seq[(String, String)]): Task[Unit] =
    for {
      _ <- clearAll()
      _ <- ZIO.foreachDiscard(facts) { case (content, vec) =>
        transactor.connect {
          sql"""
            INSERT INTO persona_facts (content, embedding)
            VALUES ($content, $vec::vector)
          """.update
        }.unit
      }
    } yield ()

  /**
   * pgvector 余弦召回：`<=>` 为距离，越小越近。
   * @param maxDistance `1 - minScore`
   */
  def recallByVector(
    queryLiteral: String,
    limit: Int,
    maxDistance: Double,
  ): Task[Seq[String]] = {
    if (limit <= 0 || queryLiteral.isBlank) ZIO.succeed(Nil)
    else
      transactor
        .connect {
          sql"""
            SELECT content,
                   (embedding <=> $queryLiteral::vector) AS distance
            FROM persona_facts
            WHERE embedding IS NOT NULL
              AND (embedding <=> $queryLiteral::vector) <= $maxDistance
            ORDER BY embedding <=> $queryLiteral::vector ASC
            LIMIT $limit
          """.query[PersonaFactHit]
        }
        .map(_.map(_.content).toSeq)
  }
}

object PersonaFactsPool {
  lazy val shared: PersonaFactsPool = new PersonaFactsPool()
}
