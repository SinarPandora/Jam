package o.lartifa.jam.pool

import o.lartifa.jam.database.{BlocksSql, NetSenseTermRecord}
import o.lartifa.jam.llm.memory.net_sense.{
  NetSenseAliasCodec,
  NetSenseConfidence,
  NetSenseDraft,
  NetSenseMeaning,
  NetSenseSources,
}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.{LocalDateTime, ZoneOffset}
import zio.blocks.sql.*

/**
 * D 区网感词条持久层：按会话作用域存词/别名/释义/用法/关联词/来源/可信度。
 * chat_type='' 且 chat_id=-1 表示全局热梗。
 */
class NetSensePool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
) {

  def upsert(
    chat: ChatInfo,
    draft: NetSenseDraft,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val term = Option(draft.term).map(_.trim.take(80)).getOrElse("")
    val meaning = Option(draft.meaning).map(_.trim.take(600)).getOrElse("")
    val usageHint = Option(draft.usageHint).map(_.trim.take(240)).getOrElse("")
    if (term.isEmpty || !NetSenseMeaning.isUsable(meaning)) ZIO.unit
    else {
      val cleanAliases = sanitizeTerms(draft.aliases, exclude = Set(term.toLowerCase), minLen = 1)
      val excludeForRelated = cleanAliases.map(_.toLowerCase).toSet + term.toLowerCase
      val cleanRelated = sanitizeTerms(draft.relatedTerms, exclude = excludeForRelated, minLen = 2)
      val aliases = NetSenseAliasCodec.encode(cleanAliases)
      val relatedTerms = NetSenseAliasCodec.encode(cleanRelated)
      val source = NetSenseSources.normalize(draft.source)
      val confidence = NetSenseConfidence.clamp(draft.confidence)
      findByTerm(chat, term).flatMap {
        case None =>
          transactor
            .connect {
              sql"""
                INSERT INTO net_sense_terms
                  (chat_type, chat_id, term, aliases, meaning, usage_hint, related_terms,
                   source, confidence, hit_count, created_at, updated_at)
                VALUES
                  (${chat.chatType}, ${chat.chatId}, $term, $aliases, $meaning, $usageHint, $relatedTerms,
                   $source, $confidence, 0, $now, $now)
              """.update
            }
            .unit
        case Some(old) if isSuppressed(old, now) && source != NetSenseSources.Manual =>
          // 抑制期内跳过自动写回；主人改词条另走 updateMeaning / Manual upsert
          ZIO.unit
        case Some(old) =>
          val mergedAliases = NetSenseAliasCodec.merge(old.aliases, cleanAliases)
          val mergedRelated = NetSenseAliasCodec.merge(old.relatedTerms, cleanRelated)
          val keepSource =
            if (NetSenseSources.normalize(old.source) == NetSenseSources.Manual) old.source
            else if (source == NetSenseSources.Manual) source
            else if (confidence >= old.confidence) source
            else old.source
          val keepConfidence =
            if (source == NetSenseSources.Manual) confidence
            else math.max(old.confidence, confidence)
          val keepMeaning =
            if (source == NetSenseSources.Manual || confidence >= old.confidence) meaning
            else old.meaning
          val keepUsage =
            if (source == NetSenseSources.Manual || confidence >= old.confidence) {
              if (usageHint.nonEmpty) usageHint else old.usageHint
            } else if (old.usageHint.trim.nonEmpty) old.usageHint
            else usageHint
          val id = old.id
          val clearSuppress = source == NetSenseSources.Manual
          if (clearSuppress)
            transactor
              .connect {
                sql"""
                  UPDATE net_sense_terms
                  SET aliases = $mergedAliases,
                      meaning = $keepMeaning,
                      usage_hint = $keepUsage,
                      related_terms = $mergedRelated,
                      source = $keepSource,
                      confidence = $keepConfidence,
                      suppress_until = NULL,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }
              .unit
          else
            transactor
              .connect {
                sql"""
                  UPDATE net_sense_terms
                  SET aliases = $mergedAliases,
                      meaning = $keepMeaning,
                      usage_hint = $keepUsage,
                      related_terms = $mergedRelated,
                      source = $keepSource,
                      confidence = $keepConfidence,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }
              .unit
      }
    }
  }

  def findByTerm(chat: ChatInfo, term: String): Task[Option[NetSenseTermRecord]] = {
    val t = Option(term).map(_.trim.take(80)).getOrElse("")
    if (t.isEmpty) ZIO.succeed(None)
    else
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, term, aliases, meaning, usage_hint, related_terms,
                   source, confidence, hit_count, suppress_until, created_at, updated_at
            FROM net_sense_terms
            WHERE chat_type = ${chat.chatType}
              AND chat_id = ${chat.chatId}
              AND lower(term) = lower($t)
            LIMIT 1
          """.query[NetSenseTermRecord]
        }
        .map(_.headOption)
  }

  def listForChat(
    chat: ChatInfo,
    limit: Int = 200,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[NetSenseTermRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, term, aliases, meaning, usage_hint, related_terms,
                   source, confidence, hit_count, suppress_until, created_at, updated_at
            FROM net_sense_terms
            WHERE (chat_type = ${chat.chatType} AND chat_id = ${chat.chatId})
               OR (chat_type = ${""} AND chat_id = ${-1L})
            ORDER BY confidence DESC, hit_count DESC, updated_at DESC, id DESC
            LIMIT $lim
          """.query[NetSenseTermRecord]
        }
        .map(_.toList.filter(r => isActive(r, now) && NetSenseMeaning.isUsable(r.meaning)))
    }
  }

  def listScopedOnly(
    chat: ChatInfo,
    limit: Int = 200,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[NetSenseTermRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, term, aliases, meaning, usage_hint, related_terms,
                   source, confidence, hit_count, suppress_until, created_at, updated_at
            FROM net_sense_terms
            WHERE chat_type = ${chat.chatType} AND chat_id = ${chat.chatId}
            ORDER BY updated_at DESC, id DESC
            LIMIT $lim
          """.query[NetSenseTermRecord]
        }
        .map(_.toList.filter(r => isActive(r, now)))
    }
  }

  def updateMeaning(
    chat: ChatInfo,
    term: String,
    meaning: String,
    confidence: Option[Int] = None,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Boolean] = {
    val t = Option(term).map(_.trim.take(80)).getOrElse("")
    val m = Option(meaning).map(_.trim.take(600)).getOrElse("")
    if (t.isEmpty || !NetSenseMeaning.isUsable(m)) ZIO.succeed(false)
    else
      findByTerm(chat, t).flatMap {
        case None => ZIO.succeed(false)
        case Some(old) =>
          val id = old.id
          val conf = confidence.map(NetSenseConfidence.clamp).getOrElse(old.confidence)
          val source = NetSenseSources.Manual
          transactor
            .connect {
              sql"""
                UPDATE net_sense_terms
                SET meaning = $m,
                    confidence = $conf,
                    source = $source,
                    suppress_until = NULL,
                    updated_at = $now
                WHERE id = $id
              """.update
            }
            .as(true)
      }
  }

  /**
   * 主人删词条：写入抑制窗，不硬删，避免夜间再抽回同词。
   */
  def deleteByTerm(
    chat: ChatInfo,
    term: String,
    suppressTtlDays: Int = 30,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Boolean] = {
    val t = Option(term).map(_.trim.take(80)).getOrElse("")
    if (t.isEmpty) ZIO.succeed(false)
    else
      findByTerm(chat, t).flatMap {
        case None => ZIO.succeed(false)
        case Some(old) =>
          val id = old.id
          val until = now.plusDays(math.max(1, suppressTtlDays).toLong)
          transactor
            .connect {
              sql"""
                UPDATE net_sense_terms
                SET suppress_until = $until,
                    updated_at = $now
                WHERE id = $id
              """.update
            }
            .as(true)
      }
  }

  def bumpHit(id: Long, now: LocalDateTime = LocalDateTime.now()): Task[Unit] =
    if (id <= 0) ZIO.unit
    else
      transactor
        .connect {
          sql"""
            UPDATE net_sense_terms
            SET hit_count = hit_count + 1,
                updated_at = $now
            WHERE id = $id
          """.update
        }
        .unit

  /**
   * 夜间遗忘：
   * 1) 清掉抑制窗已到期的被删词条（避免过期后复活回流）
   * 2) 清掉长期未再命中/更新的低可信度自动词条（以及一直 0 命中的超期非手动词条）
   */
  def pruneStaleAndExpired(
    staleIdleDays: Int,
    staleMaxConfidence: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[(Int, Int)] = {
    val manualSource = NetSenseSources.Manual
    val legacySource = NetSenseSources.Legacy
    val days = math.max(1, staleIdleDays).toLong
    val cutoff = now.minusDays(days)
    val longCutoff = now.minusDays(days * 2L)
    val maxConf = NetSenseConfidence.clamp(staleMaxConfidence)
    for {
      expired <- transactor.connect {
        sql"""
          DELETE FROM net_sense_terms
          WHERE suppress_until IS NOT NULL
            AND suppress_until <= $now
        """.update
      }
      stale <- transactor.connect {
        sql"""
          DELETE FROM net_sense_terms
          WHERE source <> $manualSource
            AND source <> $legacySource
            AND suppress_until IS NULL
            AND (
              (confidence <= $maxConf AND updated_at <= $cutoff)
              OR (hit_count <= 0 AND updated_at <= $longCutoff)
            )
        """.update
      }
    } yield (expired, stale)
  }

  /**
   * 命中优先级：精确词(0) > 别名(1) > 关联触发词(2)，同级内再按可信度与命中次数排序。
   */
  def matchHints(
    chat: ChatInfo,
    texts: Seq[String],
    maxTerms: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[NetSenseTermRecord]] = {
    val blobLower = texts.iterator.map(Option(_).getOrElse("")).mkString("\n").toLowerCase
    if (blobLower.isBlank || maxTerms <= 0) ZIO.succeed(Nil)
    else
      listForChat(chat, limit = 500, now = now).map { rows =>
        rows.flatMap { r =>
          matchTier(r, blobLower).map(tier => (tier, r))
        }.sortBy { case (tier, r) =>
          (tier, -r.confidence, -r.hitCount, -r.updatedAt.toEpochSecond(ZoneOffset.UTC), -r.id)
        }.map(_._2)
          .take(math.max(0, maxTerms))
      }
  }

  private def matchTier(row: NetSenseTermRecord, blobLower: String): Option[Int] = {
    val termKey = row.term.trim.toLowerCase
    if (termKey.nonEmpty && blobLower.contains(termKey)) Some(0)
    else {
      val aliasKeys = NetSenseAliasCodec.decode(row.aliases).map(_.trim.toLowerCase).filter(_.nonEmpty)
      if (aliasKeys.exists(blobLower.contains)) Some(1)
      else {
        val relatedKeys =
          NetSenseAliasCodec.decode(row.relatedTerms).map(_.trim.toLowerCase).filter(_.length >= 2)
        if (relatedKeys.exists(blobLower.contains)) Some(2) else None
      }
    }
  }

  private def sanitizeTerms(
    items: Iterable[String],
    exclude: Set[String],
    minLen: Int,
  ): List[String] =
    items.iterator
      .map(s => Option(s).map(_.trim.take(40)).getOrElse(""))
      .filter(s => s.length >= minLen && !exclude.contains(s.toLowerCase))
      .distinct
      .take(12)
      .toList

  private def isSuppressed(row: NetSenseTermRecord, now: LocalDateTime): Boolean =
    row.suppressUntil.exists(_.isAfter(now))

  private def isActive(row: NetSenseTermRecord, now: LocalDateTime): Boolean =
    !isSuppressed(row, now)
}

object NetSensePool {
  val Global: ChatInfo = ChatInfo("", -1L)
  val shared: NetSensePool = new NetSensePool()
}
