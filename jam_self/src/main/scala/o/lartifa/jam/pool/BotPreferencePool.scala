package o.lartifa.jam.pool

import o.lartifa.jam.database.{
  BlocksSql,
  BotPreferenceEmbeddingRow,
  BotPreferenceHit,
  BotPreferenceRecord,
}
import o.lartifa.jam.llm.memory.preference.{
  PreferenceAxes,
  PreferenceDelta,
  PreferenceOrigins,
  PreferenceSettings,
  PreferenceTopicKey,
}
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import zio.blocks.sql.*

/**
 * C 区个人喜好持久层：先天底盘 / 主人锁定 / 后天养成。
 */
class BotPreferencePool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
) {

  def listActive(limit: Int = 200): Task[List[BotPreferenceRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val status = PreferenceOrigins.StatusActive
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                   suppress_until, mention_count, last_triggered_at, updated_at
            FROM bot_preferences
            WHERE status = $status
            ORDER BY updated_at DESC, id DESC
            LIMIT $lim
          """.query[BotPreferenceRecord]
        }
        .map(_.toList)
    }
  }

  def listActiveEmbeddingLiterals(): Task[Map[String, String]] = {
    val status = PreferenceOrigins.StatusActive
    transactor
      .connect {
        sql"""
          SELECT topic_key, embedding::text AS embedding_text
          FROM bot_preferences
          WHERE status = $status AND embedding IS NOT NULL
        """.query[BotPreferenceEmbeddingRow]
      }
      .map { rows =>
        rows.iterator
          .filter(r => r.topicKey.nonEmpty && r.embeddingText.nonEmpty)
          .map(r => r.topicKey -> r.embeddingText)
          .toMap
      }
  }

  def listAllGrouped(): Task[Map[String, List[BotPreferenceRecord]]] =
    listActive(500).map(_.groupBy(r => PreferenceOrigins.normalizeOrigin(r.origin)))

  def findByTopicKey(topicKey: String): Task[Option[BotPreferenceRecord]] = {
    val key = PreferenceTopicKey.of(topicKey)
    if (key.isEmpty) ZIO.succeed(None)
    else
      transactor
        .connect {
          sql"""
            SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                   suppress_until, mention_count, last_triggered_at, updated_at
            FROM bot_preferences
            WHERE topic_key = $key
            LIMIT 1
          """.query[BotPreferenceRecord]
        }
        .map(_.headOption)
  }

  def countByOrigin(origin: String): Task[Int] = {
    val o = PreferenceOrigins.normalizeOrigin(origin)
    val status = PreferenceOrigins.StatusActive
    transactor
      .connect {
        sql"""
          SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                 suppress_until, mention_count, last_triggered_at, updated_at
          FROM bot_preferences
          WHERE origin = $o AND status = $status
        """.query[BotPreferenceRecord]
      }
      .map(_.size)
  }

  def replaceInnate(
    drafts: Seq[(String, String, Int, Int, String, String, Option[String])],
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val origin = PreferenceOrigins.Innate
    val status = PreferenceOrigins.StatusActive
    for {
      _ <- transactor.connect {
        sql"DELETE FROM bot_preferences WHERE origin = $origin".update
      }.unit
      written <- ZIO.foldLeft(drafts)(0) { case (acc, (topic, topicKey, valence, engagement, reason, keywords, emb)) =>
        val v = PreferenceAxes.clampValence(valence)
        val e = PreferenceAxes.clampEngagement(engagement)
        val mentions = 0
        findByTopicKey(topicKey).flatMap {
          case Some(old) if PreferenceOrigins.normalizeOrigin(old.origin) == PreferenceOrigins.Master =>
            // 主人已手动锁定同名主题时保留主人条目，不撞唯一键
            ZIO.succeed(acc)
          case Some(old) =>
            val id = old.id
            val updateEff = emb match {
              case Some(lit) if lit.nonEmpty =>
                transactor.connect {
                  sql"""
                    UPDATE bot_preferences
                    SET topic = $topic,
                        keywords = $keywords,
                        valence = $v,
                        engagement = $e,
                        reason = $reason,
                        origin = $origin,
                        status = $status,
                        suppress_until = NULL,
                        embedding = $lit::vector,
                        updated_at = $now
                    WHERE id = $id
                  """.update
                }.unit
              case _ =>
                transactor.connect {
                  sql"""
                    UPDATE bot_preferences
                    SET topic = $topic,
                        keywords = $keywords,
                        valence = $v,
                        engagement = $e,
                        reason = $reason,
                        origin = $origin,
                        status = $status,
                        suppress_until = NULL,
                        updated_at = $now
                    WHERE id = $id
                  """.update
                }.unit
            }
            updateEff.as(acc + 1)
          case None =>
            val insertEff = emb match {
              case Some(lit) if lit.nonEmpty =>
                transactor.connect {
                  sql"""
                    INSERT INTO bot_preferences (
                      topic, topic_key, keywords, valence, engagement, reason, origin, status,
                      suppress_until, mention_count, embedding, last_triggered_at, updated_at
                    ) VALUES (
                      $topic, $topicKey, $keywords, $v, $e, $reason, $origin, $status,
                      NULL, $mentions, $lit::vector, $now, $now
                    )
                  """.update
                }.unit
              case _ =>
                transactor.connect {
                  sql"""
                    INSERT INTO bot_preferences (
                      topic, topic_key, keywords, valence, engagement, reason, origin, status,
                      suppress_until, mention_count, last_triggered_at, updated_at
                    ) VALUES (
                      $topic, $topicKey, $keywords, $v, $e, $reason, $origin, $status,
                      NULL, $mentions, $now, $now
                    )
                  """.update
                }.unit
            }
            insertEff.as(acc + 1)
        }
      }
    } yield written
  }

  def upsertMaster(
    topic: String,
    valence: Int,
    engagement: Int,
    reason: String,
    keywords: List[String],
    embeddingLiteral: Option[String] = None,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val key = PreferenceTopicKey.of(topic)
    val name = Option(topic).map(_.trim.take(80)).getOrElse("")
    if (key.isEmpty || name.isEmpty) ZIO.unit
    else {
      val origin = PreferenceOrigins.Master
      val status = PreferenceOrigins.StatusActive
      val v = PreferenceAxes.clampValence(valence)
      val e = PreferenceAxes.clampEngagement(engagement)
      val why = Option(reason).map(_.trim.take(120)).getOrElse("")
      val kw = PreferenceTopicKey.encodeKeywords(keywords ++ List(name))
      findByTopicKey(key).flatMap {
        case Some(old) if PreferenceOrigins.normalizeOrigin(old.origin) == PreferenceOrigins.Innate =>
          ZIO.unit // 先天底盘不可被主人命令覆盖；调用方应提示改设定文件
        case Some(old) =>
          val id = old.id
          embeddingLiteral.filter(_.nonEmpty) match {
            case Some(lit) =>
              transactor.connect {
                sql"""
                  UPDATE bot_preferences
                  SET topic = $name,
                      keywords = $kw,
                      valence = $v,
                      engagement = $e,
                      reason = $why,
                      origin = $origin,
                      status = $status,
                      suppress_until = NULL,
                      embedding = $lit::vector,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }.unit
            case None =>
              transactor.connect {
                sql"""
                  UPDATE bot_preferences
                  SET topic = $name,
                      keywords = $kw,
                      valence = $v,
                      engagement = $e,
                      reason = $why,
                      origin = $origin,
                      status = $status,
                      suppress_until = NULL,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }.unit
          }
        case None =>
          val mentions = 0
          embeddingLiteral.filter(_.nonEmpty) match {
            case Some(lit) =>
              transactor.connect {
                sql"""
                  INSERT INTO bot_preferences (
                    topic, topic_key, keywords, valence, engagement, reason, origin, status,
                    suppress_until, mention_count, embedding, last_triggered_at, updated_at
                  ) VALUES (
                    $name, $key, $kw, $v, $e, $why, $origin, $status,
                    NULL, $mentions, $lit::vector, $now, $now
                  )
                """.update
              }.unit
            case None =>
              transactor.connect {
                sql"""
                  INSERT INTO bot_preferences (
                    topic, topic_key, keywords, valence, engagement, reason, origin, status,
                    suppress_until, mention_count, last_triggered_at, updated_at
                  ) VALUES (
                    $name, $key, $kw, $v, $e, $why, $origin, $status,
                    NULL, $mentions, $now, $now
                  )
                """.update
              }.unit
          }
      }
    }
  }

  def applyLearnedDelta(
    delta: PreferenceDelta,
    settings: PreferenceSettings,
    embeddingLiteral: Option[String] = None,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Boolean] = {
    val key = PreferenceTopicKey.of(delta.topic)
    val name = Option(delta.topic).map(_.trim.take(80)).getOrElse("")
    if (key.isEmpty || name.isEmpty) ZIO.succeed(false)
    else
      findByTopicKey(key).flatMap {
        case Some(old) if PreferenceOrigins.isLocked(old.origin) =>
          ZIO.succeed(false)
        case Some(old)
            if old.status == PreferenceOrigins.StatusSuppressed &&
              old.suppressUntil.forall(_.isAfter(now)) =>
          ZIO.succeed(false)
        case Some(old) =>
          if (delta.suppress) suppressById(old.id, settings.suppressTtlDays, now).as(true)
          else {
            val baseV = if (old.status == PreferenceOrigins.StatusSuppressed) 0 else old.valence
            val baseE = if (old.status == PreferenceOrigins.StatusSuppressed) 20 else old.engagement
            val v = PreferenceAxes.clampValence(
              baseV + PreferenceAxes.stepClamp(delta.valenceDelta, settings.maxValenceStep),
            )
            val e = PreferenceAxes.clampEngagement(
              baseE + PreferenceAxes.stepClamp(delta.engagementDelta, settings.maxEngagementStep),
            )
            val why =
              Option(delta.reason).map(_.trim.take(120)).filter(_.nonEmpty).getOrElse(old.reason)
            val kw = PreferenceTopicKey.encodeKeywords(
              PreferenceTopicKey.decodeKeywords(old.keywords) ++ delta.keywords ++ List(name),
            )
            val mentions = old.mentionCount + 1
            val id = old.id
            val status = PreferenceOrigins.StatusActive
            val origin = PreferenceOrigins.Learned
            embeddingLiteral.filter(_.nonEmpty) match {
              case Some(lit) =>
                transactor
                  .connect {
                    sql"""
                      UPDATE bot_preferences
                      SET topic = $name,
                          keywords = $kw,
                          valence = $v,
                          engagement = $e,
                          reason = $why,
                          origin = $origin,
                          status = $status,
                          suppress_until = NULL,
                          mention_count = $mentions,
                          embedding = $lit::vector,
                          last_triggered_at = $now,
                          updated_at = $now
                      WHERE id = $id
                    """.update
                  }
                  .as(true)
              case None =>
                transactor
                  .connect {
                    sql"""
                      UPDATE bot_preferences
                      SET topic = $name,
                          keywords = $kw,
                          valence = $v,
                          engagement = $e,
                          reason = $why,
                          origin = $origin,
                          status = $status,
                          suppress_until = NULL,
                          mention_count = $mentions,
                          last_triggered_at = $now,
                          updated_at = $now
                      WHERE id = $id
                    """.update
                  }
                  .as(true)
            }
          }
        case None =>
          if (delta.suppress) ZIO.succeed(false)
          else {
            val origin = PreferenceOrigins.Learned
            val status = PreferenceOrigins.StatusActive
            val v = PreferenceAxes.clampValence(
              PreferenceAxes.stepClamp(delta.valenceDelta, settings.maxValenceStep),
            )
            val e = PreferenceAxes.clampEngagement(
              math.max(20, PreferenceAxes.stepClamp(delta.engagementDelta, settings.maxEngagementStep) + 20),
            )
            val why = Option(delta.reason).map(_.trim.take(120)).getOrElse("")
            val kw = PreferenceTopicKey.encodeKeywords(delta.keywords ++ List(name))
            val mentions = 1
            embeddingLiteral.filter(_.nonEmpty) match {
              case Some(lit) =>
                transactor
                  .connect {
                    sql"""
                      INSERT INTO bot_preferences (
                        topic, topic_key, keywords, valence, engagement, reason, origin, status,
                        suppress_until, mention_count, embedding, last_triggered_at, updated_at
                      ) VALUES (
                        $name, $key, $kw, $v, $e, $why, $origin, $status,
                        NULL, $mentions, $lit::vector, $now, $now
                      )
                    """.update
                  }
                  .as(true)
              case None =>
                transactor
                  .connect {
                    sql"""
                      INSERT INTO bot_preferences (
                        topic, topic_key, keywords, valence, engagement, reason, origin, status,
                        suppress_until, mention_count, last_triggered_at, updated_at
                      ) VALUES (
                        $name, $key, $kw, $v, $e, $why, $origin, $status,
                        NULL, $mentions, $now, $now
                      )
                    """.update
                  }
                  .as(true)
            }
          }
      }
  }

  def suppressByTopic(
    topic: String,
    ttlDays: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Option[BotPreferenceRecord]] =
    findByTopicKey(PreferenceTopicKey.of(topic)).flatMap {
      case None => ZIO.succeed(None)
      case Some(old) if PreferenceOrigins.normalizeOrigin(old.origin) == PreferenceOrigins.Innate =>
        ZIO.succeed(Some(old))
      case Some(old) =>
        suppressById(old.id, ttlDays, now).as(Some(old))
    }

  private def suppressById(id: Long, ttlDays: Int, now: LocalDateTime): Task[Unit] = {
    val status = PreferenceOrigins.StatusSuppressed
    val until = now.plus(math.max(1, ttlDays).toLong, ChronoUnit.DAYS)
    transactor
      .connect {
        sql"""
          UPDATE bot_preferences
          SET status = $status,
              suppress_until = $until,
              updated_at = $now
          WHERE id = $id
        """.update
      }
      .unit
  }

  def clearLearned(): Task[Int] = {
    val origin = PreferenceOrigins.Learned
    transactor
      .connect {
        sql"DELETE FROM bot_preferences WHERE origin = $origin".update
      }
  }

  def decayLearned(
    idleDays: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val origin = PreferenceOrigins.Learned
    val status = PreferenceOrigins.StatusActive
    for {
      rows <- transactor
        .connect {
          sql"""
            SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                   suppress_until, mention_count, last_triggered_at, updated_at
            FROM bot_preferences
            WHERE origin = $origin AND status = $status
          """.query[BotPreferenceRecord]
        }
        .map(_.toList)
      changed <- ZIO.foldLeft(rows)(0) { (acc, row) =>
        val idle = ChronoUnit.DAYS.between(row.lastTriggeredAt, now).toInt
        if (idle < math.max(1, idleDays)) ZIO.succeed(acc)
        else {
          val steps = math.max(1, idle / math.max(1, idleDays))
          val v =
            if (row.valence > 0) math.max(0, row.valence - 8 * steps)
            else if (row.valence < 0) math.min(0, row.valence + 8 * steps)
            else 0
          val e = math.max(0, row.engagement - 10 * steps)
          val id = row.id
          if (math.abs(v) <= 4 && e <= 8) {
            val dead = PreferenceOrigins.StatusSuppressed
            val until = now.plus(7, ChronoUnit.DAYS)
            transactor
              .connect {
                sql"""
                  UPDATE bot_preferences
                  SET valence = $v,
                      engagement = $e,
                      status = $dead,
                      suppress_until = $until,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }
              .as(acc + 1)
          } else {
            transactor
              .connect {
                sql"""
                  UPDATE bot_preferences
                  SET valence = $v,
                      engagement = $e,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }
              .as(acc + 1)
          }
        }
      }
    } yield changed
  }

  def trimLearnedOverMax(maxLearned: Int): Task[Int] = {
    val cap = math.max(1, maxLearned)
    val origin = PreferenceOrigins.Learned
    val status = PreferenceOrigins.StatusActive
    for {
      rows <- transactor
        .connect {
          sql"""
            SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                   suppress_until, mention_count, last_triggered_at, updated_at
            FROM bot_preferences
            WHERE origin = $origin AND status = $status
            ORDER BY last_triggered_at ASC, id ASC
          """.query[BotPreferenceRecord]
        }
        .map(_.toList)
      drop = math.max(0, rows.size - cap)
      _ <- ZIO.foreachDiscard(rows.take(drop)) { r =>
        val id = r.id
        transactor.connect {
          sql"DELETE FROM bot_preferences WHERE id = $id".update
        }.unit
      }
    } yield drop
  }

  def expireOldSuppressions(now: LocalDateTime = LocalDateTime.now()): Task[Int] = {
    val status = PreferenceOrigins.StatusSuppressed
    transactor
      .connect {
        sql"""
          DELETE FROM bot_preferences
          WHERE status = $status
            AND suppress_until IS NOT NULL
            AND suppress_until <= $now
        """.update
      }
  }

  def recallByVector(
    queryLiteral: String,
    limit: Int,
    maxDistance: Double,
  ): Task[List[BotPreferenceHit]] = {
    if (limit <= 0 || queryLiteral.isBlank) ZIO.succeed(Nil)
    else {
      val status = PreferenceOrigins.StatusActive
      val lim = SqlLiteral(limit.toString)
      transactor
        .connect {
          sql"""
            SELECT id, topic, topic_key, keywords, valence, engagement, reason, origin, status,
                   mention_count, last_triggered_at, updated_at,
                   (embedding <=> $queryLiteral::vector) AS distance
            FROM bot_preferences
            WHERE status = $status
              AND embedding IS NOT NULL
              AND (embedding <=> $queryLiteral::vector) <= $maxDistance
            ORDER BY embedding <=> $queryLiteral::vector ASC
            LIMIT $lim
          """.query[BotPreferenceHit]
        }
        .map(_.toList)
    }
  }
}

object BotPreferencePool {
  lazy val shared: BotPreferencePool = new BotPreferencePool()
}
