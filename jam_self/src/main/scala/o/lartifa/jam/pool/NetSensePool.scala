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

import java.time.LocalDateTime
import zio.blocks.sql.*

/**
 * D 区网感词条持久层：按会话作用域存词/别名/释义/来源/可信度。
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
    val meaning = Option(draft.meaning).map(_.trim.take(200)).getOrElse("")
    if (term.isEmpty || !NetSenseMeaning.isUsable(meaning)) ZIO.unit
    else {
      val aliases = NetSenseAliasCodec.encode(draft.aliases)
      val source = NetSenseSources.normalize(draft.source)
      val confidence = NetSenseConfidence.clamp(draft.confidence)
      findByTerm(chat, term).flatMap {
        case None =>
          transactor
            .connect {
              sql"""
                INSERT INTO net_sense_terms
                  (chat_type, chat_id, term, aliases, meaning, source, confidence, hit_count, created_at, updated_at)
                VALUES
                  (${chat.chatType}, ${chat.chatId}, $term, $aliases, $meaning, $source, $confidence, 0, $now, $now)
              """.update
            }
            .unit
        case Some(old) if isSuppressed(old, now) && source != NetSenseSources.Manual =>
          // 抑制期内跳过自动写回；主人改词条另走 updateMeaning / Manual upsert
          ZIO.unit
        case Some(old) =>
          val mergedAliases = NetSenseAliasCodec.merge(old.aliases, draft.aliases)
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
          val id = old.id
          val clearSuppress = source == NetSenseSources.Manual
          if (clearSuppress)
            transactor
              .connect {
                sql"""
                  UPDATE net_sense_terms
                  SET aliases = $mergedAliases,
                      meaning = $keepMeaning,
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
            SELECT id, chat_type, chat_id, term, aliases, meaning, source, confidence,
                   hit_count, suppress_until, created_at, updated_at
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
            SELECT id, chat_type, chat_id, term, aliases, meaning, source, confidence,
                   hit_count, suppress_until, created_at, updated_at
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
            SELECT id, chat_type, chat_id, term, aliases, meaning, source, confidence,
                   hit_count, suppress_until, created_at, updated_at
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
    val m = Option(meaning).map(_.trim.take(200)).getOrElse("")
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
   * 精确词 + 别名子串命中；按可信度与命中次数排序，受条数上限。
   */
  def matchHints(
    chat: ChatInfo,
    texts: Seq[String],
    maxTerms: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[NetSenseTermRecord]] = {
    val blob = texts.iterator.map(Option(_).getOrElse("")).mkString("\n")
    if (blob.isBlank || maxTerms <= 0) ZIO.succeed(Nil)
    else
      listForChat(chat, limit = 500, now = now).map { rows =>
        rows
          .filter { r =>
            val keys = r.term :: NetSenseAliasCodec.decode(r.aliases)
            keys.exists(k => k.nonEmpty && blob.contains(k))
          }
          .sortBy(r => (-r.confidence, -r.hitCount, -r.updatedAt.toString.hashCode))
          .take(math.max(0, maxTerms))
      }
  }

  private def isSuppressed(row: NetSenseTermRecord, now: LocalDateTime): Boolean =
    row.suppressUntil.exists(_.isAfter(now))

  private def isActive(row: NetSenseTermRecord, now: LocalDateTime): Boolean =
    !isSuppressed(row, now)
}

object NetSensePool {
  val Global: ChatInfo = ChatInfo("", -1L)
  val shared: NetSensePool = new NetSensePool()
}
