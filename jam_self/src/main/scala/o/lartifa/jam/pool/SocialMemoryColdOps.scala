package o.lartifa.jam.pool

import o.lartifa.jam.database.SocialProfileFactRecord
import o.lartifa.jam.llm.memory.social.{SocialFactConsolidator, SocialKinds, SocialSettings}
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import zio.blocks.sql.*

/**
 * 社交事实冷热流转：闲置/超限降入 cold、唤醒强化与回温。
 * 从 [[SocialMemoryPool]] 拆出，避免主文件继续变长。
 */
private[pool] trait SocialMemoryColdOps {
  protected def transactor: TransactorZIO

  protected def listActiveFactsRaw(qqId: Long): Task[List[SocialProfileFactRecord]]

  protected def listRecentProfilesForAliasMatch(limit: Int): Task[List[o.lartifa.jam.database.SocialProfileRecord]]

  /**
   * 闲置处理：impression 真删；preference / merit / address 的 hot 条目降入 cold（不删）。
   * 返回删除条数 + 降档条数。
   */
  def retireStaleAutoFacts(
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val autoSource = SocialKinds.SourceAuto
    val activeStatus = SocialKinds.StatusActive
    val hotTier = SocialKinds.TierHot
    val coldTier = SocialKinds.TierCold
    val impKind = SocialKinds.Impression
    val prefKind = SocialKinds.Preference
    val meritKind = SocialKinds.Merit
    val addrKind = SocialKinds.Address
    val impCutoff = now.minus(math.max(1, settings.impressionIdleDays).toLong, ChronoUnit.DAYS)
    val prefCutoff = now.minus(math.max(1, settings.preferenceIdleDays).toLong, ChronoUnit.DAYS)
    val meritCutoff = now.minus(math.max(1, settings.meritIdleDays).toLong, ChronoUnit.DAYS)
    val addrCutoff = now.minus(math.max(1, settings.addressIdleDays).toLong, ChronoUnit.DAYS)
    for {
      deleted <- transactor.connect {
        sql"""
          DELETE FROM social_profile_facts
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $impKind AND last_confirmed_at <= $impCutoff
        """.update
      }
      demotedPref <- transactor.connect {
        sql"""
          UPDATE social_profile_facts
          SET memory_tier = $coldTier, confirm_count = 0, updated_at = $now
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $prefKind AND memory_tier = $hotTier
            AND last_confirmed_at <= $prefCutoff
        """.update
      }
      demotedMerit <- transactor.connect {
        sql"""
          UPDATE social_profile_facts
          SET memory_tier = $coldTier, confirm_count = 0, updated_at = $now
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $meritKind AND memory_tier = $hotTier
            AND last_confirmed_at <= $meritCutoff
        """.update
      }
      demotedAddr <- transactor.connect {
        sql"""
          UPDATE social_profile_facts
          SET memory_tier = $coldTier, confirm_count = 0, updated_at = $now
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $addrKind AND memory_tier = $hotTier
            AND last_confirmed_at <= $addrCutoff
        """.update
      }
    } yield deleted + demotedPref + demotedMerit + demotedAddr
  }

  /**
   * 每个 (qqId, 作用域桶) 热层最多保留 maxPerBucket 条活跃 auto 事实；
   * 超出的最久未确认条目降入 cold（不删）。address 与高确认次数优先留热层。
   */
  def trimFactsOverBucketCap(qqId: Long, maxPerBucket: Int): Task[Int] = {
    val cap = math.max(1, maxPerBucket)
    if (qqId <= 0) ZIO.succeed(0)
    else
      listActiveFactsRaw(qqId).flatMap { raw =>
        val hotAutos =
          raw.filter(f =>
            SocialKinds.normalizeSource(f.source) == SocialKinds.SourceAuto &&
            !SocialFactConsolidator.isInternalLock(f) &&
            SocialKinds.isHot(f.memoryTier),
          )
        val demoteIds =
          hotAutos
            .groupBy(f => SocialFactConsolidator.normalizeBucket(f.scope, f.sourceChat))
            .values
            .flatMap { bucketFacts =>
              if (bucketFacts.size <= cap) Nil
              else
                bucketFacts
                  .sortBy { f =>
                    val kindRank =
                      SocialKinds.normalizeKind(f.kind) match {
                        case SocialKinds.Address => 0
                        case SocialKinds.Merit   => 1
                        case _                   => 2
                      }
                    (
                      kindRank,
                      -math.max(1, f.confirmCount),
                      -f.lastConfirmedAt.toEpochSecond(java.time.ZoneOffset.UTC),
                      -f.lastConfirmedAt.getNano,
                      -f.id,
                    )
                  }
                  .drop(cap)
                  .map(_.id)
            }
            .toList
        demoteFactsToCold(qqId, demoteIds)
      }
  }

  def trimAllFactsOverBucketCap(maxPerBucket: Int): Task[Int] =
    listRecentProfilesForAliasMatch(5000).flatMap { profiles =>
      ZIO.foldLeft(profiles.map(_.qqId))(0) { (acc, qqId) =>
        trimFactsOverBucketCap(qqId, maxPerBucket).map(acc + _)
      }
    }

  /** 冷档案被开口唤醒后强化：confirm_count+1，达阈值可升回热层。 */
  def reinforceColdFacts(
    factIds: Iterable[Long],
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val ids = factIds.iterator.filter(_ > 0).toList.distinct
    if (ids.isEmpty) ZIO.succeed(0)
    else {
      val threshold = math.max(1, settings.reheatConfirmThreshold)
      val hotTier = SocialKinds.TierHot
      val coldTier = SocialKinds.TierCold
      val activeStatus = SocialKinds.StatusActive
      ZIO
        .foldLeft(ids)(0) { (acc, id) =>
          transactor
            .connect {
              sql"""
                SELECT id, qq_id, kind, content, source, status, suppress_until,
                       last_confirmed_at, updated_at, scope, source_chat,
                       memory_tier, confirm_count
                FROM social_profile_facts
                WHERE id = $id AND status = $activeStatus AND memory_tier = $coldTier
                LIMIT 1
              """.query[SocialProfileFactRecord]
            }
            .map(_.headOption)
            .flatMap {
              case None => ZIO.succeed(acc)
              case Some(old) =>
                val nextCount = math.max(0, old.confirmCount) + 1
                val nextTier =
                  if (nextCount >= threshold) hotTier else coldTier
                transactor
                  .connect {
                    sql"""
                      UPDATE social_profile_facts
                      SET confirm_count = $nextCount,
                          memory_tier = $nextTier,
                          last_confirmed_at = $now,
                          updated_at = $now
                      WHERE id = $id
                    """.update
                  }
                  .as(acc + 1)
            }
        }
    }
  }

  /** 写入历史回扫等场景：按指定冷热层插入（默认 cold）。 */
  def insertFactWithTier(
    qqId: Long,
    kind: String,
    content: String,
    scope: String,
    sourceChat: String,
    memoryTier: String,
    confirmCount: Int = 1,
    source: String = SocialKinds.SourceAuto,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val text = Option(content).map(_.trim.take(200)).getOrElse("")
    if (qqId <= 0 || text.isEmpty) ZIO.unit
    else {
      val k = SocialKinds.normalizeKind(kind)
      val src = SocialKinds.normalizeSource(source)
      val status = SocialKinds.StatusActive
      val sc = SocialKinds.normalizeScope(scope)
      val chat = if (sc == SocialKinds.ScopeGlobal) "" else Option(sourceChat).map(_.trim).getOrElse("")
      val tier = SocialKinds.normalizeTier(memoryTier)
      val count = math.max(0, confirmCount)
      transactor
        .connect {
          sql"""
            INSERT INTO social_profile_facts (
              qq_id, kind, content, source, status, suppress_until,
              last_confirmed_at, updated_at, scope, source_chat,
              memory_tier, confirm_count
            ) VALUES (
              $qqId, $k, $text, $src, $status, NULL,
              $now, $now, $sc, $chat,
              $tier, $count
            )
          """.update
        }
        .unit
    }
  }

  private def demoteFactsToCold(qqId: Long, ids: List[Long]): Task[Int] = {
    if (ids.isEmpty) ZIO.succeed(0)
    else {
      val coldTier = SocialKinds.TierCold
      val now = LocalDateTime.now()
      ZIO
        .foreachDiscard(ids) { id =>
          transactor
            .connect {
              sql"""
                UPDATE social_profile_facts
                SET memory_tier = $coldTier, confirm_count = 0, updated_at = $now
                WHERE id = $id AND qq_id = $qqId
              """.update
            }
            .unit
        }
        .as(ids.size)
    }
  }
}
