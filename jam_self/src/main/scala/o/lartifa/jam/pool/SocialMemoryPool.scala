package o.lartifa.jam.pool

import o.lartifa.jam.database.{
  BlocksSql,
  SocialPendingProfileRecord,
  SocialProfileFactRecord,
  SocialProfileRecord,
  SocialRelationRecord,
}
import o.lartifa.jam.llm.memory.social.{
  SocialAliasCodec,
  SocialAliasFactRules,
  SocialDelta,
  SocialFactConsolidator,
  SocialFactDraft,
  SocialKinds,
  SocialPendingDelta,
  SocialProfileDelta,
  SocialRelationDelta,
  SocialScopeGuard,
  SocialSettings,
}
import o.lartifa.jam.model.ChatInfo
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import zio.blocks.sql.*

/**
 * B 区社交记忆持久层：跨群人物卡、印象条目与两两关系。
 */
class SocialMemoryPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
) {

  def getProfile(qqId: Long): Task[Option[SocialProfileRecord]] =
    if (qqId <= 0) ZIO.succeed(None)
    else
      transactor
        .connect {
          sql"""
            SELECT qq_id, preferred_name, aliases, familiarity, affinity, stance, stance_source,
                   interaction_count, last_seen_at, updated_at
            FROM social_profiles
            WHERE qq_id = $qqId
            LIMIT 1
          """.query[SocialProfileRecord]
        }
        .map(_.headOption)

  def getProfiles(qqIds: Iterable[Long]): Task[Map[Long, SocialProfileRecord]] = {
    val ids = qqIds.iterator.filter(_ > 0).toList.distinct
    if (ids.isEmpty) ZIO.succeed(Map.empty)
    else
      ZIO
        .foreach(ids)(id => getProfile(id).map(_.map(id -> _)))
        .map(_.flatten.toMap)
  }

  def listActiveFacts(
    qqIds: Iterable[Long],
    viewerChat: ChatInfo = ChatInfo.None,
  ): Task[Map[Long, List[SocialProfileFactRecord]]] = {
    val ids = qqIds.iterator.filter(_ > 0).toList.distinct
    if (ids.isEmpty) ZIO.succeed(Map.empty)
    else
      ZIO
        .foreach(ids) { id =>
          listActiveFactsFor(id, viewerChat).map(id -> _)
        }
        .map(_.toMap)
  }

  def listActiveFactsFor(
    qqId: Long,
    viewerChat: ChatInfo = ChatInfo.None,
  ): Task[List[SocialProfileFactRecord]] =
    listActiveFactsRaw(qqId).map { all =>
      val viewerKey = SocialScopeGuard.chatKey(viewerChat)
      all
        .filter { f =>
          !f.content.startsWith(SocialKinds.MasterNameLockPrefix) &&
          SocialScopeGuard.factVisibleTo(f.scope, f.sourceChat, viewerKey)
        }
        .sortBy { f =>
          val isMaster = if (SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster) 0 else 1
          val ts = Option(f.lastConfirmedAt)
          val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
          val nano = ts.map(-_.getNano).getOrElse(0)
          (isMaster, sec, nano, -f.id)
        }
    }

  /** 是否存在主人锁定的首选称呼。 */
  def hasMasterLockedName(qqId: Long): Task[Boolean] =
    listActiveFactsRaw(qqId).map { all =>
      all.exists { f =>
        SocialKinds.normalizeKind(f.kind) == SocialKinds.Address &&
        SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster &&
        f.content.startsWith(SocialKinds.MasterNameLockPrefix)
      }
    }

  /** 写库去重 / 抑制用：返回该人全部活跃事实，不做会话过滤。 */
  private def listActiveFactsRaw(qqId: Long): Task[List[SocialProfileFactRecord]] =
    if (qqId <= 0) ZIO.succeed(Nil)
    else {
      val status = SocialKinds.StatusActive
      transactor
        .connect {
          sql"""
            SELECT id, qq_id, kind, content, source, status, suppress_until,
                   last_confirmed_at, updated_at, scope, source_chat
            FROM social_profile_facts
            WHERE qq_id = $qqId AND status = $status
            ORDER BY id ASC
          """.query[SocialProfileFactRecord]
        }
        .map(_.toList)
    }

  def listActiveSuppressionTerms(
    qqIds: Iterable[Long],
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Map[Long, List[String]]] = {
    val ids = qqIds.iterator.filter(_ > 0).toList.distinct
    if (ids.isEmpty) ZIO.succeed(Map.empty)
    else
      ZIO
        .foreach(ids) { id =>
          listSuppressionsFor(id, now).map(id -> _)
        }
        .map(_.toMap)
  }

  private def listSuppressionsFor(qqId: Long, now: LocalDateTime): Task[List[String]] = {
    val status = SocialKinds.StatusSuppressed
    transactor
      .connect {
        sql"""
          SELECT id, qq_id, kind, content, source, status, suppress_until,
                 last_confirmed_at, updated_at, scope, source_chat
          FROM social_profile_facts
          WHERE qq_id = $qqId
            AND status = $status
            AND (suppress_until IS NULL OR suppress_until > $now)
          ORDER BY id ASC
        """.query[SocialProfileFactRecord]
      }
      .map(_.iterator.map(_.content.trim).filter(_.nonEmpty).toList)
  }

  def listRecentProfilesForAliasMatch(limit: Int): Task[List[SocialProfileRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT qq_id, preferred_name, aliases, familiarity, affinity, stance, stance_source,
                   interaction_count, last_seen_at, updated_at
            FROM social_profiles
            ORDER BY last_seen_at DESC, qq_id DESC
            LIMIT $lim
          """.query[SocialProfileRecord]
        }
        .map(_.toList)
    }
  }

  /** 列出全部已认识人物卡（供按需群成员查询与群成员列表求交集）。 */
  def listAllProfiles(): Task[List[SocialProfileRecord]] =
    transactor
      .connect {
        sql"""
          SELECT qq_id, preferred_name, aliases, familiarity, affinity, stance, stance_source,
                 interaction_count, last_seen_at, updated_at
          FROM social_profiles
          ORDER BY last_seen_at DESC, qq_id DESC
        """.query[SocialProfileRecord]
      }
      .map(_.toList)

  /**
   * 本群认识人 QQ：存在本群 chat 域 active 事实，或本群 chat 域关系的一端。
   * 不含仅有全局证据、也不用成员表证明「在群」。
   */
  def listQqIdsKnownInChat(chat: ChatInfo): Task[List[Long]] = {
    val key = SocialScopeGuard.chatKey(chat)
    if (key.isEmpty) ZIO.succeed(Nil)
    else {
      val status = SocialKinds.StatusActive
      val scope = SocialKinds.ScopeChat
      for {
        fromFacts <- transactor
          .connect {
            sql"""
              SELECT DISTINCT qq_id
              FROM social_profile_facts
              WHERE status = $status
                AND scope = $scope
                AND source_chat = $key
            """.query[Long]
          }
          .map(_.toList)
        fromRelA <- transactor
          .connect {
            sql"""
              SELECT DISTINCT user_a
              FROM social_relations
              WHERE scope = $scope
                AND source_chat = $key
            """.query[Long]
          }
          .map(_.toList)
        fromRelB <- transactor
          .connect {
            sql"""
              SELECT DISTINCT user_b
              FROM social_relations
              WHERE scope = $scope
                AND source_chat = $key
            """.query[Long]
          }
          .map(_.toList)
      } yield (fromFacts ++ fromRelA ++ fromRelB).filter(_ > 0).distinct
    }
  }

  def listRelationsAmong(
    qqIds: Iterable[Long],
    minEvidence: Int,
    viewerChat: ChatInfo = ChatInfo.None,
  ): Task[List[SocialRelationRecord]] = {
    val ids = qqIds.iterator.filter(_ > 0).toList.distinct
    if (ids.sizeIs < 2) ZIO.succeed(Nil)
    else {
      val minEv = math.max(1, minEvidence)
      ZIO
        .foreach(ids)(id => listRelationsFor(id, viewerChat))
        .map { nested =>
          nested.flatten
            .groupBy(_.id)
            .values
            .map(_.head)
            .filter { r =>
              ids.contains(r.userA) && ids.contains(r.userB) &&
                (SocialKinds.normalizeSource(r.source) == SocialKinds.SourceMaster ||
                  r.evidenceCount >= minEv)
            }
            .toList
            .sortBy(_.id)
        }
    }
  }

  def listRelationsFor(
    qqId: Long,
    viewerChat: ChatInfo = ChatInfo.None,
  ): Task[List[SocialRelationRecord]] =
    if (qqId <= 0) ZIO.succeed(Nil)
    else
      listRelationsTouching(qqId).map(
        _.filter(r =>
          SocialScopeGuard.relationVisibleTo(r.scope, r.sourceChat, viewerChat, r.userA, r.userB),
        ),
      )

  private def listRelationsTouching(qqId: Long): Task[List[SocialRelationRecord]] =
    transactor
      .connect {
        sql"""
          SELECT id, user_a, user_b, relation, evidence_count, source, last_seen_at, updated_at,
                 scope, source_chat, seen_chats
          FROM social_relations
          WHERE user_a = $qqId OR user_b = $qqId
          ORDER BY id ASC
        """.query[SocialRelationRecord]
      }
      .map(_.toList)

  /** 实时触达：新建或更新名片 / 互动计数 / 最近现身时间。 */
  def touchSpeaker(
    qqId: Long,
    observedName: String,
    now: LocalDateTime = LocalDateTime.now(),
    botSelfId: Long = 0L,
    botName: String = "",
    maxAliases: Int = SocialSettings().maxAliasesPerPerson,
  ): Task[Unit] = {
    if (qqId <= 0) ZIO.unit
    else {
      val rawName = Option(observedName).map(_.trim).filter(_.nonEmpty).getOrElse("")
      val lockedBot = botSelfId > 0 && qqId == botSelfId
      val lockedBotName = Option(botName).map(_.trim).filter(_.nonEmpty).getOrElse("")
      for {
        blocked <-
          if (rawName.isEmpty || lockedBot) ZIO.succeed(false)
          else isAliasSuppressed(qqId, rawName, now)
        name =
          if (lockedBot) lockedBotName
          else if (blocked) ""
          else rawName
        _ <- getProfile(qqId).flatMap {
          case None =>
            val aliases =
              if (lockedBot || name.isEmpty) "" else SocialAliasCodec.encode(List(name))
            val preferred =
              if (lockedBot) lockedBotName.take(80) else name.take(80)
            val fam = if (lockedBot) 100 else 10
            val aff = 0
            val stance = ""
            val source =
              if (lockedBot) SocialKinds.SourceMaster else SocialKinds.SourceAuto
            val count = 1
            transactor
              .connect {
                sql"""
                  INSERT INTO social_profiles (
                    qq_id, preferred_name, aliases, familiarity, affinity, stance, stance_source,
                    interaction_count, last_seen_at, updated_at
                  ) VALUES (
                    $qqId, $preferred, $aliases, $fam, $aff, $stance, $source,
                    $count, $now, $now
                  )
                """.update
              }
              .unit
          case Some(old) =>
            val preferred =
              if (lockedBot) {
                if (lockedBotName.nonEmpty) lockedBotName.take(80) else old.preferredName
              } else if (old.preferredName.trim.nonEmpty) old.preferredName
              else name.take(80)
            val mergedAliases =
              if (lockedBot || name.isEmpty) old.aliases
              else SocialAliasCodec.cap(SocialAliasCodec.merge(old.aliases, List(name)), preferred, maxAliases)
            val count = old.interactionCount + 1
            transactor
              .connect {
                sql"""
                  UPDATE social_profiles
                  SET preferred_name = $preferred,
                      aliases = $mergedAliases,
                      interaction_count = $count,
                      last_seen_at = $now,
                      updated_at = $now
                  WHERE qq_id = $qqId
                """.update
              }
              .unit
        }
      } yield ()
    }
  }

  /** 外号是否处于抑制期内（纠偏后禁止 touchSpeaker 写回）。仅做精确匹配或新名包含被禁词，避免长禁词误伤短新名。 */
  def isAliasSuppressed(
    qqId: Long,
    alias: String,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Boolean] = {
    val needle = Option(alias).map(_.trim).filter(_.nonEmpty).map(_.toLowerCase).getOrElse("")
    if (qqId <= 0 || needle.isEmpty) ZIO.succeed(false)
    else
      listSuppressionsFor(qqId, now).map { terms =>
        SocialAliasCodec.matchesSuppression(alias, terms)
      }
  }

  /** 仅确保人物行存在，不增加互动计数（供增量写库与主人命令调用）。 */
  private def ensureProfile(
    qqId: Long,
    seedName: String,
    now: LocalDateTime,
  ): Task[Unit] =
    if (qqId <= 0) ZIO.unit
    else
      getProfile(qqId).flatMap {
        case Some(_) => ZIO.unit
        case None =>
          val name = Option(seedName).map(_.trim).filter(_.nonEmpty).getOrElse("")
          val aliases = if (name.isEmpty) "" else SocialAliasCodec.encode(List(name))
          val preferred = name.take(80)
          val fam = 10
          val aff = 0
          val stance = ""
          val source = SocialKinds.SourceAuto
          val count = 0
          transactor
            .connect {
              sql"""
                INSERT INTO social_profiles (
                  qq_id, preferred_name, aliases, familiarity, affinity, stance, stance_source,
                  interaction_count, last_seen_at, updated_at
                ) VALUES (
                  $qqId, $preferred, $aliases, $fam, $aff, $stance, $source,
                  $count, $now, $now
                )
              """.update
            }
            .unit
      }

  def applyDelta(
    delta: SocialDelta,
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
    botSelfId: Long = 0L,
    botName: String = "",
  ): Task[Unit] =
    for {
      _ <- ZIO.foreachDiscard(delta.profiles)(
        applyProfileDelta(_, settings, now, botSelfId = botSelfId, botName = botName),
      )
      _ <- ZIO.foreachDiscard(delta.relations)(applyRelationDelta(_, now))
    } yield ()

  private def applyProfileDelta(
    d: SocialProfileDelta,
    settings: SocialSettings,
    now: LocalDateTime,
    botSelfId: Long = 0L,
    botName: String = "",
  ): Task[Unit] =
    if (d.qqId <= 0) ZIO.unit
    else {
      val isBotSelf = botSelfId > 0 && d.qqId == botSelfId
      val lockedBotName = Option(botName).map(_.trim).filter(_.nonEmpty).getOrElse("")
      val (aliasesFromFacts, keptFacts) = SocialAliasFactRules.partitionFacts(d.facts)
      val addAliasesRaw = (d.addAliases ++ aliasesFromFacts).map(_.trim).filter(_.nonEmpty).distinct
      val seedName =
        if (isBotSelf) lockedBotName
        else d.preferredName.getOrElse("").trim
      for {
        _ <- ensureProfile(d.qqId, seedName, now)
        masterLockedName <- if (isBotSelf) ZIO.succeed(false) else hasMasterLockedName(d.qqId)
        _ <-
          if (d.removeAliases.isEmpty) ZIO.unit
          else
            removeAliasesAndSuppress(
              d.qqId,
              d.removeAliases,
              settings.suppressTtlDays,
              now,
              fromMaster = false,
            )
        // removeAliases 可能刚写入抑制；合并外号前再读一遍，挡住被禁串写回
        suppressTerms <- listSuppressionsFor(d.qqId, now)
        addAliases = addAliasesRaw.filterNot(SocialAliasCodec.matchesSuppression(_, suppressTerms))
        oldOpt <- getProfile(d.qqId)
        _ <- oldOpt match {
          case None => ZIO.unit
          case Some(old) =>
            val famStep = math.max(0, settings.maxFamiliarityStep)
            val affStep = math.max(0, settings.maxAffinityStep)
            val famDelta =
              if (isBotSelf) 0
              else math.max(-famStep, math.min(famStep, d.familiarityDelta))
            val affDelta =
              if (isBotSelf) 0
              else math.max(-affStep, math.min(affStep, d.affinityDelta))
            val familiarity =
              if (isBotSelf) old.familiarity
              else math.max(0, math.min(100, old.familiarity + famDelta))
            val affinity =
              if (isBotSelf) old.affinity
              else math.max(-50, math.min(50, old.affinity + affDelta))
            val preferred =
              if (isBotSelf) {
                if (lockedBotName.nonEmpty) lockedBotName.take(80) else old.preferredName
              } else if (masterLockedName && old.preferredName.trim.nonEmpty) {
                old.preferredName
              } else {
                d.preferredName.map(_.trim.take(80)).filter(_.nonEmpty).getOrElse(old.preferredName)
              }
            val aliases =
              if (isBotSelf) {
                val merged = SocialAliasCodec.merge(
                  SocialAliasCodec.without(old.aliases, d.removeAliases),
                  addAliases,
                )
                // 本名永不进外号表，避免 ensureProfile 种子名污染
                val cleaned = SocialAliasCodec.filterNotSuppressed(
                  SocialAliasCodec.without(
                    merged,
                    Option(lockedBotName).filter(_.nonEmpty).toList ++ d.removeAliases,
                  ),
                  suppressTerms,
                )
                SocialAliasCodec.cap(cleaned, "", settings.maxAliasesPerPerson)
              } else {
                val preferredForAlias =
                  if (masterLockedName) Option(old.preferredName).filter(_.trim.nonEmpty).toList
                  else d.preferredName.toList
                val merged = SocialAliasCodec.merge(
                  SocialAliasCodec.without(old.aliases, d.removeAliases),
                  addAliases ++ preferredForAlias,
                )
                val cleaned = SocialAliasCodec.filterNotSuppressed(merged, suppressTerms)
                SocialAliasCodec.cap(cleaned, preferred, settings.maxAliasesPerPerson)
              }
            val lockedMaster =
              SocialKinds.normalizeSource(old.stanceSource) == SocialKinds.SourceMaster
            val stance =
              if (isBotSelf || lockedMaster) old.stance
              else
                d.stance.map(_.trim.take(160)).filter(_.nonEmpty).getOrElse(old.stance)
            val stanceSource =
              if (isBotSelf) old.stanceSource
              else if (lockedMaster) old.stanceSource
              else SocialKinds.SourceAuto
            val qqId = d.qqId
            transactor
              .connect {
                sql"""
                  UPDATE social_profiles
                  SET preferred_name = $preferred,
                      aliases = $aliases,
                      familiarity = $familiarity,
                      affinity = $affinity,
                      stance = $stance,
                      stance_source = $stanceSource,
                      last_seen_at = $now,
                      updated_at = $now
                  WHERE qq_id = $qqId
                """.update
              }
              .unit
        }
        // 先按关键词移除被本轮对话推翻的旧 auto 事实（仅删 auto，不写入 suppressed）
        _ <- retireAutoFactsByKeywords(d.qqId, d.retireFacts)
        // 纯外号陈述已拆进 aliases，这里只写真正的记忆事实
        _ <- ZIO.foreachDiscard(keptFacts)(f => upsertFact(f.copy(qqId = d.qqId), settings, now))
      } yield ()
    }

  /**
   * 删掉误记外号，并写入 address 抑制条目，防止 touchSpeaker 把旧群名片写回来；
   * 同时抑制「被叫 xx / xx 是外号」这类相关印象，避免外号栏清了印象里还挂着。
   * 若当前 preferred_name 恰好是被删外号之一：主人调用时允许清空并解除主锁；自动反思调用时若已被主人锁定则不动。
   */
  def removeAliasesAndSuppress(
    qqId: Long,
    aliases: Iterable[String],
    ttlDays: Int,
    now: LocalDateTime = LocalDateTime.now(),
    fromMaster: Boolean = false,
  ): Task[Unit] = {
    val remove = aliases.iterator.map(_.trim).filter(_.nonEmpty).toList.distinct
    if (qqId <= 0 || remove.isEmpty) ZIO.unit
    else {
      val days = math.max(1, ttlDays)
      val until = now.plus(days.toLong, ChronoUnit.DAYS)
      val status = SocialKinds.StatusSuppressed
      val kind = SocialKinds.Address
      val source = if (fromMaster) SocialKinds.SourceMaster else SocialKinds.SourceAuto
      val scope = SocialKinds.ScopeGlobal
      val sourceChat = ""
      for {
        masterLocked <- if (fromMaster) ZIO.succeed(false) else hasMasterLockedName(qqId)
        oldOpt <- getProfile(qqId)
        _ <- oldOpt match {
          case None => ZIO.unit
          case Some(old) =>
            val cleaned = SocialAliasCodec.without(old.aliases, remove)
            val matchesPreferred =
              remove.exists(r => r.equalsIgnoreCase(old.preferredName.trim))
            val dropPreferred = matchesPreferred && (fromMaster || !masterLocked)
            val preferred = if (dropPreferred) "" else old.preferredName
            for {
              _ <- transactor
                .connect {
                  sql"""
                    UPDATE social_profiles
                    SET preferred_name = $preferred,
                        aliases = $cleaned,
                        updated_at = $now
                    WHERE qq_id = $qqId
                  """.update
                }
                .unit
              _ <-
                if (dropPreferred && fromMaster) clearMasterNameLocks(qqId)
                else ZIO.unit
            } yield ()
        }
        _ <- ZIO.foreachDiscard(remove) { alias =>
          val content = alias.take(200)
          listSuppressionsFor(qqId, now).flatMap { existing =>
            if (existing.exists(t => t.trim.equalsIgnoreCase(content))) ZIO.unit
            else
              transactor
                .connect {
                  sql"""
                    INSERT INTO social_profile_facts (
                      qq_id, kind, content, source, status, suppress_until,
                      last_confirmed_at, updated_at, scope, source_chat
                    ) VALUES (
                      $qqId, $kind, $content, $source, $status, $until,
                      $now, $now, $scope, $sourceChat
                    )
                  """.update
                }
                .unit
          }
        }
        _ <- suppressNicknameRelatedFacts(qqId, remove, until, now)
      } yield ()
    }
  }

  /** 抑制「被叫 xx / xx 是外号」类事实；保留含用法规则的 address 说明。 */
  private def suppressNicknameRelatedFacts(
    qqId: Long,
    aliases: List[String],
    until: LocalDateTime,
    now: LocalDateTime,
  ): Task[Unit] = {
    val status = SocialKinds.StatusSuppressed
    listActiveFactsRaw(qqId).flatMap { facts =>
      val hit = facts.filter(f =>
        !f.content.startsWith(SocialKinds.MasterNameLockPrefix) &&
          aliases.exists(a => SocialAliasFactRules.isNicknameRelatedFact(f.content, a)),
      )
      ZIO.foreachDiscard(hit) { f =>
        val id = f.id
        transactor
          .connect {
            sql"""
              UPDATE social_profile_facts
              SET status = $status,
                  suppress_until = $until,
                  updated_at = $now
              WHERE id = $id
            """.update
          }
          .unit
      }
    }
  }

  private def clearMasterNameLocks(qqId: Long): Task[Unit] =
    listActiveFactsRaw(qqId).flatMap { all =>
      val lockIds = all
        .filter(f =>
          SocialKinds.normalizeKind(f.kind) == SocialKinds.Address &&
            SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster &&
            f.content.startsWith(SocialKinds.MasterNameLockPrefix),
        )
        .map(_.id)
      ZIO.foreachDiscard(lockIds) { id =>
        transactor
          .connect {
            sql"""DELETE FROM social_profile_facts WHERE id = $id""".update
          }
          .unit
      }
    }

  private def applyRelationDelta(
    d: SocialRelationDelta,
    now: LocalDateTime,
  ): Task[Unit] = {
    val rawA = d.userA
    val rawB = d.userB
    val relation = Option(d.relation).map(_.trim.take(200)).getOrElse("")
    if (rawA <= 0 || rawB <= 0 || rawA == rawB || relation.isEmpty) ZIO.unit
    else {
      val userA = math.min(rawA, rawB)
      val userB = math.max(rawA, rawB)
      val source = SocialKinds.normalizeSource(d.source)
      val incomingChat = Option(d.sourceChat).map(_.trim).getOrElse("")
      findRelation(userA, userB).flatMap {
        case None =>
          val evidence = 1
          val seen = SocialAliasCodec.encode(SocialScopeGuard.mergeSeenChats("", incomingChat))
          val scope =
            if (SocialScopeGuard.shouldUpgradeRelationGlobal(SocialAliasCodec.decode(seen), source))
              SocialKinds.ScopeGlobal
            else SocialKinds.normalizeScope(d.scope)
          val sourceChat =
            if (scope == SocialKinds.ScopeGlobal) ""
            else incomingChat
          transactor
            .connect {
              sql"""
                INSERT INTO social_relations (
                  user_a, user_b, relation, evidence_count, source, last_seen_at, updated_at,
                  scope, source_chat, seen_chats
                ) VALUES (
                  $userA, $userB, $relation, $evidence, $source, $now, $now,
                  $scope, $sourceChat, $seen
                )
              """.update
            }
            .unit
        case Some(old) =>
          val mergedSeen =
            SocialAliasCodec.encode(SocialScopeGuard.mergeSeenChats(old.seenChats, incomingChat))
          if (SocialKinds.normalizeSource(old.source) == SocialKinds.SourceMaster &&
            source != SocialKinds.SourceMaster
          ) {
            // 主人锁定的关系边：自动路径只刷新时间、加印证与 seen_chats，不改文案
            val evidence = old.evidenceCount + 1
            val scope = SocialKinds.ScopeGlobal
            val sourceChat = ""
            transactor
              .connect {
                sql"""
                  UPDATE social_relations
                  SET evidence_count = $evidence,
                      last_seen_at = $now,
                      updated_at = $now,
                      scope = $scope,
                      source_chat = $sourceChat,
                      seen_chats = $mergedSeen
                  WHERE user_a = $userA AND user_b = $userB
                """.update
              }
              .unit
          } else {
            val evidence = old.evidenceCount + 1
            val src =
              if (source == SocialKinds.SourceMaster) SocialKinds.SourceMaster else old.source
            val text =
              if (source == SocialKinds.SourceMaster || old.relation.trim.isEmpty) relation
              else old.relation
            val scope =
              if (SocialScopeGuard.shouldUpgradeRelationGlobal(SocialAliasCodec.decode(mergedSeen), src))
                SocialKinds.ScopeGlobal
              else if (SocialKinds.normalizeScope(old.scope) == SocialKinds.ScopeGlobal)
                SocialKinds.ScopeGlobal
              else SocialKinds.normalizeScope(d.scope)
            val sourceChat =
              if (scope == SocialKinds.ScopeGlobal) ""
              else if (old.sourceChat.trim.nonEmpty) old.sourceChat
              else incomingChat
            transactor
              .connect {
                sql"""
                  UPDATE social_relations
                  SET relation = $text,
                      evidence_count = $evidence,
                      source = $src,
                      last_seen_at = $now,
                      updated_at = $now,
                      scope = $scope,
                      source_chat = $sourceChat,
                      seen_chats = $mergedSeen
                  WHERE user_a = $userA AND user_b = $userB
                """.update
              }
              .unit
          }
      }
    }
  }

  private def findRelation(userA: Long, userB: Long): Task[Option[SocialRelationRecord]] =
    transactor
      .connect {
        sql"""
          SELECT id, user_a, user_b, relation, evidence_count, source, last_seen_at, updated_at,
                 scope, source_chat, seen_chats
          FROM social_relations
          WHERE user_a = $userA AND user_b = $userB
          LIMIT 1
        """.query[SocialRelationRecord]
      }
      .map(_.headOption)

  private def upsertFact(
    draft: SocialFactDraft,
    settings: SocialSettings,
    now: LocalDateTime,
  ): Task[Unit] = {
    val qqId = draft.qqId
    val content = Option(draft.content).map(_.trim.take(200)).getOrElse("")
    if (qqId <= 0 || content.isEmpty) ZIO.unit
    else if (draft.suppress) suppressByKeyword(qqId, content, settings.suppressTtlDays, now).unit
    else {
      val kind = SocialKinds.normalizeKind(draft.kind)
      val source = SocialKinds.normalizeSource(draft.source)
      for {
        needles <- listSuppressionsFor(qqId, now)
        blocked = needles.exists(n => n.nonEmpty && content.contains(n))
        _ <-
          if (blocked && source != SocialKinds.SourceMaster) ZIO.unit
          else
            listActiveFactsRaw(qqId).flatMap { existing =>
              val normContent = normalizeForDedupe(content)
              val draftBucket = SocialFactConsolidator.normalizeBucket(draft.scope, draft.sourceChat)
              val sameBucketHit = existing.find { f =>
                SocialKinds.normalizeKind(f.kind) == kind &&
                normalizeForDedupe(f.content) == normContent &&
                SocialFactConsolidator.normalizeBucket(f.scope, f.sourceChat) == draftBucket
              }
              val globalHit = existing.find { f =>
                SocialKinds.normalizeKind(f.kind) == kind &&
                normalizeForDedupe(f.content) == normContent &&
                SocialKinds.normalizeScope(f.scope) == SocialKinds.ScopeGlobal
              }
              val hit = sameBucketHit.orElse(globalHit)
              hit match {
                case Some(old)
                    if SocialKinds.normalizeSource(old.source) == SocialKinds.SourceMaster &&
                      source != SocialKinds.SourceMaster =>
                  ZIO.unit
                case Some(old) =>
                  val id = old.id
                  val keepSource =
                    if (SocialKinds.normalizeSource(old.source) == SocialKinds.SourceMaster)
                      SocialKinds.SourceMaster
                    else source
                  val status = SocialKinds.StatusActive
                  val oldIsGlobal = SocialKinds.normalizeScope(old.scope) == SocialKinds.ScopeGlobal
                  val scope =
                    if (keepSource == SocialKinds.SourceMaster || oldIsGlobal) SocialKinds.ScopeGlobal
                    else SocialKinds.normalizeScope(draft.scope)
                  val sourceChat =
                    if (scope == SocialKinds.ScopeGlobal) ""
                    else Option(draft.sourceChat).map(_.trim).filter(_.nonEmpty).getOrElse(old.sourceChat)
                  transactor
                    .connect {
                      sql"""
                        UPDATE social_profile_facts
                        SET content = $content,
                            kind = $kind,
                            source = $keepSource,
                            status = $status,
                            suppress_until = NULL,
                            last_confirmed_at = $now,
                            updated_at = $now,
                            scope = $scope,
                            source_chat = $sourceChat
                        WHERE id = $id
                      """.update
                    }
                    .unit
                case None =>
                  val status = SocialKinds.StatusActive
                  val scope =
                    if (source == SocialKinds.SourceMaster) SocialKinds.ScopeGlobal
                    else SocialKinds.normalizeScope(draft.scope)
                  val sourceChat =
                    if (scope == SocialKinds.ScopeGlobal) ""
                    else Option(draft.sourceChat).map(_.trim).getOrElse("")
                  transactor
                    .connect {
                      sql"""
                        INSERT INTO social_profile_facts (
                          qq_id, kind, content, source, status, suppress_until,
                          last_confirmed_at, updated_at, scope, source_chat
                        ) VALUES (
                          $qqId, $kind, $content, $source, $status, NULL,
                          $now, $now, $scope, $sourceChat
                        )
                      """.update
                    }
                    .unit
              }
            }
      } yield ()
    }
  }

  def addMasterFact(qqId: Long, content: String, kindHint: String = ""): Task[Unit] = {
    val text = Option(content).map(_.trim.take(200)).getOrElse("")
    if (qqId <= 0 || text.isEmpty) ZIO.unit
    else {
      val kind =
        if (kindHint.trim.nonEmpty) SocialKinds.normalizeKind(kindHint)
        else guessKind(text)
      val now = LocalDateTime.now()
      val draft = SocialFactDraft(
        qqId = qqId,
        kind = kind,
        content = text,
        source = SocialKinds.SourceMaster,
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
      )
      for {
        _ <- ensureProfile(qqId, "", now)
        _ <- upsertFact(draft, SocialSettings(), now)
      } yield ()
    }
  }

  def setMasterStance(qqId: Long, stance: String): Task[Unit] = {
    val text = Option(stance).map(_.trim.take(160)).getOrElse("")
    if (qqId <= 0 || text.isEmpty) ZIO.unit
    else {
      val now = LocalDateTime.now()
      val source = SocialKinds.SourceMaster
      for {
        _ <- ensureProfile(qqId, "", now)
        _ <- transactor
          .connect {
            sql"""
              UPDATE social_profiles
              SET stance = $text,
                  stance_source = $source,
                  updated_at = $now
              WHERE qq_id = $qqId
            """.update
          }
          .unit
      } yield ()
    }
  }

  def setPreferredName(qqId: Long, name: String): Task[Unit] = {
    val text = Option(name).map(_.trim.take(80)).getOrElse("")
    if (qqId <= 0 || text.isEmpty) ZIO.unit
    else {
      val now = LocalDateTime.now()
      val lockContent = s"${SocialKinds.MasterNameLockPrefix}$text".take(200)
      val kind = SocialKinds.Address
      val source = SocialKinds.SourceMaster
      val statusActive = SocialKinds.StatusActive
      val statusSuppressed = SocialKinds.StatusSuppressed
      val scope = SocialKinds.ScopeGlobal
      val sourceChat = ""
      for {
        _ <- ensureProfile(qqId, text, now)
        _ <- getProfile(qqId).flatMap {
          case None => ZIO.unit
          case Some(old) =>
            val aliases = SocialAliasCodec.merge(old.aliases, List(text))
            transactor
              .connect {
                sql"""
                  UPDATE social_profiles
                  SET preferred_name = $text,
                      aliases = $aliases,
                      updated_at = $now
                  WHERE qq_id = $qqId
                """.update
              }
              .unit
        }
        // 主人重新指定称呼时，解除同名词的旧抑制并写入主锁标记
        _ <- transactor
          .connect {
            sql"""
              DELETE FROM social_profile_facts
              WHERE qq_id = $qqId AND status = $statusSuppressed AND content = $text
            """.update
          }
          .unit
        _ <- clearMasterNameLocks(qqId)
        _ <- transactor
          .connect {
            sql"""
              INSERT INTO social_profile_facts (
                qq_id, kind, content, source, status, suppress_until,
                last_confirmed_at, updated_at, scope, source_chat
              ) VALUES (
                $qqId, $kind, $lockContent, $source, $statusActive, NULL,
                $now, $now, $scope, $sourceChat
              )
            """.update
          }
          .unit
      } yield ()
    }
  }

  def upsertMasterRelation(userA: Long, userB: Long, relation: String): Task[Unit] =
    applyRelationDelta(
      SocialRelationDelta(
        userA = userA,
        userB = userB,
        relation = relation,
        source = SocialKinds.SourceMaster,
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
      ),
      LocalDateTime.now(),
    )

  def deleteRelation(userA: Long, userB: Long): Task[Boolean] = {
    if (userA <= 0 || userB <= 0 || userA == userB) ZIO.succeed(false)
    else {
      val a = math.min(userA, userB)
      val b = math.max(userA, userB)
      transactor
        .connect {
          sql"""
            DELETE FROM social_relations
            WHERE user_a = $a AND user_b = $b
          """.update
        }
        .map(_ > 0)
    }
  }

  def suppressByKeyword(
    qqId: Long,
    keyword: String,
    ttlDays: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[List[String]] = {
    val key = Option(keyword).map(_.trim).getOrElse("")
    if (qqId <= 0 || key.isEmpty) ZIO.succeed(Nil)
    else {
      val days = math.max(1, ttlDays)
      val until = now.plus(days.toLong, ChronoUnit.DAYS)
      for {
        facts <- listActiveFactsRaw(qqId)
        hit = facts.filter(f => f.content.contains(key))
        status = SocialKinds.StatusSuppressed
        _ <- ZIO.foreachDiscard(hit) { f =>
          val id = f.id
          transactor
            .connect {
              sql"""
                UPDATE social_profile_facts
                SET status = $status,
                    suppress_until = $until,
                    updated_at = $now
                WHERE id = $id
              """.update
            }
            .unit
        }
        _ <-
          if (hit.nonEmpty) ZIO.unit
          else {
            val kind = SocialKinds.Preference
            val source = SocialKinds.SourceMaster
            val content = key.take(200)
            val scope = SocialKinds.ScopeGlobal
            val sourceChat = ""
            transactor
              .connect {
                sql"""
                  INSERT INTO social_profile_facts (
                    qq_id, kind, content, source, status, suppress_until,
                    last_confirmed_at, updated_at, scope, source_chat
                  ) VALUES (
                    $qqId, $kind, $content, $source, $status, $until,
                    $now, $now, $scope, $sourceChat
                  )
                """.update
              }
              .unit
          }
      } yield hit.map(_.content)
    }
  }

  def clearPerson(qqId: Long): Task[Unit] =
    if (qqId <= 0) ZIO.unit
    else
      for {
        _ <- transactor.connect {
          sql"DELETE FROM social_profile_facts WHERE qq_id = $qqId".update
        }.unit
        _ <- transactor.connect {
          sql"DELETE FROM social_profiles WHERE qq_id = $qqId".update
        }.unit
        _ <- transactor.connect {
          sql"""
            DELETE FROM social_relations
            WHERE user_a = $qqId OR user_b = $qqId
          """.update
        }.unit
      } yield ()

  /**
   * 夜间规则折叠：
   * 1) 本群非 impression 的 auto 条目若已被全局同 kind 条目重复/包含，收起本群保留全局
   * 2) 同一 (kind, scope, source_chat) 桶内去重与短包含折叠
   * 淘汰行直接删除，不写成 suppressed，以免污染禁写回关键词表。
   */
  def collapseNearDuplicateAutoFacts(qqId: Long): Task[Int] =
    listActiveFactsRaw(qqId).flatMap { rawFacts =>
      val usable = rawFacts.filterNot(SocialFactConsolidator.isInternalLock)
      val globalNormsByKind: Map[String, List[String]] =
        usable
          .filter(f => SocialKinds.normalizeScope(f.scope) == SocialKinds.ScopeGlobal)
          .groupBy(f => SocialKinds.normalizeKind(f.kind))
          .view
          .mapValues(_.map(f => normalizeForDedupe(f.content)).filter(_.nonEmpty))
          .toMap

      val dropIds = scala.collection.mutable.LinkedHashSet.empty[Long]

      // 1) 本群 address/preference 被全局同 kind 覆盖 → 收起本群留全局
      usable.foreach { f =>
        val kind = SocialKinds.normalizeKind(f.kind)
        val isAuto = SocialKinds.normalizeSource(f.source) == SocialKinds.SourceAuto
        val isChat = SocialKinds.normalizeScope(f.scope) == SocialKinds.ScopeChat
        if (isAuto && isChat && kind != SocialKinds.Impression) {
          val norm = normalizeForDedupe(f.content)
          val globals = globalNormsByKind.getOrElse(kind, Nil)
          val covered = globals.exists { g =>
            g == norm || (norm.length >= 4 && g.contains(norm))
          }
          if (covered) dropIds.add(f.id)
        }
      }

      // 2) 同 (kind, scope, sourceChat) 桶内去重与短包含折叠
      val remaining = usable.filterNot(f => dropIds.contains(f.id))
      val byBucket =
        remaining.groupBy { f =>
          (SocialKinds.normalizeKind(f.kind), SocialFactConsolidator.normalizeBucket(f.scope, f.sourceChat))
        }
      byBucket.values.foreach { bucketFacts =>
        val (masters, autos) =
          bucketFacts.partition(f => SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster)
        val masterNorms = masters.map(f => normalizeForDedupe(f.content)).filter(_.nonEmpty)

        // 先收起被同桶 master 重复/包含的 auto
        val afterMaster = autos.filter { a =>
          val norm = normalizeForDedupe(a.content)
          val dupMaster = masterNorms.exists(m => m == norm || (norm.length >= 4 && m.contains(norm)))
          if (dupMaster) { dropIds.add(a.id); false }
          else true
        }

        // 同桶完全去噪相同的 auto：留最新确认/最新 id
        val uniqAutos =
          afterMaster
            .groupBy(a => normalizeForDedupe(a.content))
            .values
            .flatMap { gs =>
              val sorted = gs.sortBy { f =>
                (
                  f.lastConfirmedAt.toEpochSecond(java.time.ZoneOffset.UTC),
                  f.lastConfirmedAt.getNano,
                  f.id,
                )
              }.reverse
              sorted.drop(1).foreach(f => dropIds.add(f.id))
              sorted.headOption
            }
            .toList

        // 同桶长句包含短句（短句 >= 6 去噪字符）→ 收起短句
        val byLenDesc = uniqAutos.sortBy(f => (-normalizeForDedupe(f.content).length, -f.id))
        byLenDesc.foreach { short =>
          val sn = normalizeForDedupe(short.content)
          if (sn.length >= 6 && !dropIds.contains(short.id)) {
            val subsumed = byLenDesc.exists { long =>
              long.id != short.id && !dropIds.contains(long.id) && {
                val ln = normalizeForDedupe(long.content)
                ln.length > sn.length && ln.contains(sn)
              }
            }
            if (subsumed) dropIds.add(short.id)
          }
        }
      }

      val ids = dropIds.toList
      ZIO
        .foreachDiscard(ids) { id =>
          transactor
            .connect {
              sql"""
                DELETE FROM social_profile_facts
                WHERE id = $id AND qq_id = $qqId
              """.update
            }
            .unit
        }
        .as(ids.size)
    }

  /** 读取单人全部活跃事实（不含内部称呼锁定标记），供夜间按桶整理使用。 */
  def listActiveFactsForConsolidation(qqId: Long): Task[List[SocialProfileFactRecord]] =
    listActiveFactsRaw(qqId).map(_.filterNot(SocialFactConsolidator.isInternalLock))

  /**
   * 仅替换指定 (scope, sourceChat) 桶里已确认待替换的 auto 条目；
   * 绝对不碰 master、其他桶、或并发新插入的行。
   */
  def replaceBucketAutoFacts(
    qqId: Long,
    bucket: SocialFactConsolidator.BucketKey,
    expectedReplacedIds: List[Long],
    newDrafts: List[SocialFactDraft],
    now: LocalDateTime = LocalDateTime.now(),
    confirmedAt: Option[LocalDateTime] = None,
  ): Task[Unit] =
    if (qqId <= 0 || expectedReplacedIds.isEmpty) ZIO.unit
    else {
      val autoSource = SocialKinds.SourceAuto
      val bucketScope = SocialKinds.normalizeScope(bucket.scope)
      val bucketChat = if (bucketScope == SocialKinds.ScopeGlobal) "" else bucket.sourceChat
      val activeStatus = SocialKinds.StatusActive
      val keptConfirmedAt = confirmedAt.getOrElse(now)
      for {
        _ <- ZIO.foreachDiscard(expectedReplacedIds.distinct) { id =>
          transactor
            .connect {
              sql"""
                DELETE FROM social_profile_facts
                WHERE id = $id
                  AND qq_id = $qqId
                  AND source = $autoSource
                  AND scope = $bucketScope
              """.update
            }
            .unit
        }
        _ <- ZIO.foreachDiscard(newDrafts) { d =>
          val kind = SocialKinds.normalizeKind(d.kind)
          val content = Option(d.content).map(_.trim.take(200)).getOrElse("")
          if (content.isEmpty) ZIO.unit
          else
            transactor
              .connect {
                sql"""
                  INSERT INTO social_profile_facts (
                    qq_id, kind, content, source, status, suppress_until,
                    last_confirmed_at, updated_at, scope, source_chat
                  ) VALUES (
                    $qqId, $kind, $content, $autoSource, $activeStatus, NULL,
                    $keptConfirmedAt, $now, $bucketScope, $bucketChat
                  )
                """.update
              }
              .unit
        }
      } yield ()
    }

  /**
   * 对话里明确推翻旧印象时，只删匹配的活跃 auto 条目，不写入 suppressed（允许以后重新写新事实）。
   */
  def retireAutoFactsByKeywords(qqId: Long, keywords: Iterable[String]): Task[Int] = {
    val needles =
      keywords.iterator.map(s => Option(s).map(_.trim.toLowerCase).getOrElse("")).filter(_.length >= 2).toList.distinct
    if (qqId <= 0 || needles.isEmpty) ZIO.succeed(0)
    else
      listActiveFactsRaw(qqId).flatMap { raw =>
        val dropIds =
          raw
            .filter { f =>
              SocialKinds.normalizeSource(f.source) == SocialKinds.SourceAuto &&
              !SocialFactConsolidator.isInternalLock(f) &&
              needles.exists(n => f.content.toLowerCase.contains(n))
            }
            .map(_.id)
        ZIO
          .foreachDiscard(dropIds) { id =>
            transactor
              .connect {
                sql"""
                  DELETE FROM social_profile_facts
                  WHERE id = $id AND qq_id = $qqId
                """.update
              }
              .unit
          }
          .as(dropIds.size)
      }
  }

  /**
   * 夜间按 kind 闲置天数自动遗忘过期 auto 事实（不动 master、不写 suppressed）。
   */
  def retireStaleAutoFacts(
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val autoSource = SocialKinds.SourceAuto
    val activeStatus = SocialKinds.StatusActive
    val impKind = SocialKinds.Impression
    val prefKind = SocialKinds.Preference
    val addrKind = SocialKinds.Address
    val impCutoff = now.minus(math.max(1, settings.impressionIdleDays).toLong, ChronoUnit.DAYS)
    val prefCutoff = now.minus(math.max(1, settings.preferenceIdleDays).toLong, ChronoUnit.DAYS)
    val addrCutoff = now.minus(math.max(1, settings.addressIdleDays).toLong, ChronoUnit.DAYS)
    for {
      n1 <- transactor.connect {
        sql"""
          DELETE FROM social_profile_facts
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $impKind AND last_confirmed_at <= $impCutoff
        """.update
      }
      n2 <- transactor.connect {
        sql"""
          DELETE FROM social_profile_facts
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $prefKind AND last_confirmed_at <= $prefCutoff
        """.update
      }
      n3 <- transactor.connect {
        sql"""
          DELETE FROM social_profile_facts
          WHERE source = $autoSource AND status = $activeStatus
            AND kind = $addrKind AND last_confirmed_at <= $addrCutoff
        """.update
      }
    } yield n1 + n2 + n3
  }

  /**
   * 夜间清理长期未再出现的 auto 关系边（强印证>=3 放宽保留更久，master 永不删）。
   */
  def retireStaleRelations(
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val autoSource = SocialKinds.SourceAuto
    val weakCutoff = now.minus(math.max(1, settings.relationIdleDays).toLong, ChronoUnit.DAYS)
    val strongCutoff = now.minus(math.max(1, settings.strongRelationIdleDays).toLong, ChronoUnit.DAYS)
    for {
      n1 <- transactor.connect {
        sql"""
          DELETE FROM social_relations
          WHERE source = $autoSource AND evidence_count < 3 AND last_seen_at <= $weakCutoff
        """.update
      }
      n2 <- transactor.connect {
        sql"""
          DELETE FROM social_relations
          WHERE source = $autoSource AND evidence_count >= 3 AND last_seen_at <= $strongCutoff
        """.update
      }
    } yield n1 + n2
  }

  /**
   * 每个 (qqId, 作用域桶) 最多保留 maxPerBucket 条活跃 auto 事实，超出的按最久未确认淘汰。
   */
  def trimFactsOverBucketCap(qqId: Long, maxPerBucket: Int): Task[Int] = {
    val cap = math.max(1, maxPerBucket)
    if (qqId <= 0) ZIO.succeed(0)
    else
      listActiveFactsRaw(qqId).flatMap { raw =>
        val autos =
          raw.filter(f =>
            SocialKinds.normalizeSource(f.source) == SocialKinds.SourceAuto &&
            !SocialFactConsolidator.isInternalLock(f),
          )
        val dropIds =
          autos
            .groupBy(f => SocialFactConsolidator.normalizeBucket(f.scope, f.sourceChat))
            .values
            .flatMap { bucketFacts =>
              if (bucketFacts.size <= cap) Nil
              else
                bucketFacts
                  .sortBy { f =>
                    (
                      -f.lastConfirmedAt.toEpochSecond(java.time.ZoneOffset.UTC),
                      -f.lastConfirmedAt.getNano,
                      -f.id,
                    )
                  }
                  .drop(cap)
                  .map(_.id)
            }
            .toList
        ZIO
          .foreachDiscard(dropIds) { id =>
            transactor
              .connect {
                sql"""
                  DELETE FROM social_profile_facts
                  WHERE id = $id AND qq_id = $qqId
                """.update
              }
              .unit
          }
          .as(dropIds.size)
      }
  }

  def trimAllFactsOverBucketCap(maxPerBucket: Int): Task[Int] =
    listRecentProfilesForAliasMatch(5000).flatMap { profiles =>
      ZIO.foldLeft(profiles.map(_.qqId))(0) { (acc, qqId) =>
        trimFactsOverBucketCap(qqId, maxPerBucket).map(acc + _)
      }
    }

  def collapseAllNearDuplicateAutoFacts(): Task[Int] =
    listRecentProfilesForAliasMatch(5000).flatMap { profiles =>
      ZIO
        .foldLeft(profiles.map(_.qqId))(0) { (acc, qqId) =>
          collapseNearDuplicateAutoFacts(qqId).map(acc + _)
        }
    }

  def expireOldSuppressions(now: LocalDateTime = LocalDateTime.now()): Task[Int] = {
    val status = SocialKinds.StatusSuppressed
    transactor
      .connect {
        sql"""
          DELETE FROM social_profile_facts
          WHERE status = $status
            AND suppress_until IS NOT NULL
            AND suppress_until <= $now
        """.update
      }
  }

  /** 读取当前会话里尚未认领的人物草稿（按最近更新倒序）。 */
  def listPending(chat: ChatInfo, limit: Int = 50): Task[List[SocialPendingProfileRecord]] = {
    val chatType = Option(chat.chatType).map(_.trim).getOrElse("")
    val chatId = chat.chatId
    val n = math.max(0, limit)
    if (chatType.isEmpty || chatId <= 0 || n == 0) ZIO.succeed(Nil)
    else {
      val status = SocialKinds.PendingStatusPending
      val lim = SqlLiteral(n.toString)
      transactor
        .connect {
          sql"""
            SELECT id, chat_type, chat_id, name, aliases, facts, introducer_qq, relation_hint,
                   status, claimed_qq, created_at, updated_at
            FROM social_pending_profiles
            WHERE chat_type = $chatType AND chat_id = $chatId AND status = $status
            ORDER BY updated_at DESC, id DESC
            LIMIT $lim
          """.query[SocialPendingProfileRecord]
        }
        .map(_.toList)
    }
  }

  /** 写入或合并同群同名待认领草稿。 */
  def upsertPending(
    chat: ChatInfo,
    draft: SocialPendingDelta,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Unit] = {
    val chatType = Option(chat.chatType).map(_.trim).getOrElse("")
    val chatId = chat.chatId
    val name = Option(draft.name).map(_.trim.take(80)).getOrElse("")
    if (chatType.isEmpty || chatId <= 0 || name.length < 2) ZIO.unit
    else {
      val draftNames = (name :: draft.aliases).map(_.trim.toLowerCase).filter(_.length >= 2).toSet
      listPending(chat).flatMap { existing =>
        val hit = existing.find { p =>
          val pNames = (p.name :: SocialAliasCodec.decode(p.aliases))
            .map(_.trim.toLowerCase)
            .filter(_.length >= 2)
          pNames.exists(draftNames.contains)
        }
        hit match {
          case Some(old) =>
            val id = old.id
            val mergedAliases = SocialAliasCodec.merge(old.aliases, (name :: draft.aliases).filterNot(_ == old.name))
            val mergedFacts = SocialAliasCodec.encode(
              (SocialAliasCodec.decode(old.facts) ++ draft.facts).distinct.take(8),
            )
            val intro = if (old.introducerQQ > 0) old.introducerQQ else draft.introducerQQ
            val rel =
              if (old.relationHint.trim.nonEmpty) old.relationHint
              else draft.relationHint.trim.take(200)
            transactor
              .connect {
                sql"""
                  UPDATE social_pending_profiles
                  SET aliases = $mergedAliases,
                      facts = $mergedFacts,
                      introducer_qq = $intro,
                      relation_hint = $rel,
                      updated_at = $now
                  WHERE id = $id
                """.update
              }
              .unit
          case None =>
            val aliases = SocialAliasCodec.encode(draft.aliases.filterNot(_ == name))
            val facts = SocialAliasCodec.encode(draft.facts.distinct.take(8))
            val intro = math.max(0L, draft.introducerQQ)
            val rel = Option(draft.relationHint).map(_.trim.take(200)).getOrElse("")
            val status = SocialKinds.PendingStatusPending
            transactor
              .connect {
                sql"""
                  INSERT INTO social_pending_profiles (
                    chat_type, chat_id, name, aliases, facts, introducer_qq, relation_hint,
                    status, claimed_qq, created_at, updated_at
                  ) VALUES (
                    $chatType, $chatId, $name, $aliases, $facts, $intro, $rel,
                    $status, NULL, $now, $now
                  )
                """.update
              }
              .unit
        }
      }
    }
  }

  /**
   * 发言人现身或自报家门时，精准匹配同群待认领草稿并合并进正式档案。
   */
  def claimPendingForSpeaker(
    chat: ChatInfo,
    qqId: Long,
    candidateNames: Seq[String],
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val keys = candidateNames.map(n => Option(n).map(_.trim.toLowerCase).getOrElse("")).filter(_.length >= 2).toSet
    if (qqId <= 0 || keys.isEmpty || chat.chatId <= 0) ZIO.succeed(0)
    else
      listPending(chat).flatMap { pending =>
        val hits = pending.filter { p =>
          val pNames = (p.name :: SocialAliasCodec.decode(p.aliases))
            .map(_.trim.toLowerCase)
            .filter(_.length >= 2)
          pNames.exists(keys.contains)
        }
        if (hits.isEmpty) ZIO.succeed(0)
        else
          for {
            existingProfile <- getProfile(qqId)
            hasPreferred = existingProfile.exists(_.preferredName.trim.nonEmpty)
            _ <- ZIO.foreachDiscard(hits) { p =>
              val allAliases = (p.name :: SocialAliasCodec.decode(p.aliases)).filter(_.trim.nonEmpty).distinct
              val chatKey = SocialScopeGuard.chatKey(chat)
              val factDrafts = SocialAliasCodec
                .decode(p.facts)
                .map { c =>
                  SocialScopeGuard.forceChatScope(
                    SocialFactDraft(qqId, guessKind(c), c, SocialKinds.SourceAuto),
                    chatKey,
                  )
                }
              val profileDelta = SocialProfileDelta(
                qqId = qqId,
                preferredName = if (hasPreferred) None else Option(p.name).map(_.trim).filter(_.nonEmpty),
                addAliases = allAliases,
                facts = factDrafts,
              )
              val relDelta =
                if (p.introducerQQ > 0 && p.introducerQQ != qqId && p.relationHint.trim.nonEmpty)
                  List(
                    SocialScopeGuard.enforceRelation(
                      SocialRelationDelta(p.introducerQQ, qqId, p.relationHint.trim, SocialKinds.SourceAuto),
                      chatKey,
                    ),
                  )
                else Nil
              val id = p.id
              val claimed = SocialKinds.PendingStatusClaimed
              for {
                _ <- applyDelta(SocialDelta(profiles = List(profileDelta), relations = relDelta), settings, now)
                _ <- transactor
                  .connect {
                    sql"""
                      UPDATE social_pending_profiles
                      SET status = $claimed,
                          claimed_qq = $qqId,
                          updated_at = $now
                      WHERE id = $id
                    """.update
                  }
                  .unit
              } yield ()
            }
          } yield hits.size
      }
  }

  def expireOldPending(
    ttlDays: Int,
    now: LocalDateTime = LocalDateTime.now(),
  ): Task[Int] = {
    val cutoff = now.minus(math.max(1, ttlDays).toLong, ChronoUnit.DAYS)
    val status = SocialKinds.PendingStatusPending
    transactor
      .connect {
        sql"""
          DELETE FROM social_pending_profiles
          WHERE status = $status
            AND updated_at <= $cutoff
        """.update
      }
  }

  private def guessKind(content: String): String = {
    val t = content.trim
    if (
      t.contains("称呼") || t.contains("叫") || t.contains("姐姐") || t.contains("哥哥") ||
        t.contains("主人") || t.startsWith("称")
    ) SocialKinds.Address
    else if (t.contains("觉得") || t.contains("印象") || t.contains("人设")) SocialKinds.Impression
    else SocialKinds.Preference
  }

  private def normalizeForDedupe(raw: String): String =
    Option(raw).getOrElse("").replaceAll("\\s+", "").toLowerCase
}

object SocialMemoryPool {
  lazy val shared: SocialMemoryPool = new SocialMemoryPool()
}
