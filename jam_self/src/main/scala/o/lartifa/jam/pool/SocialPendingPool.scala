package o.lartifa.jam.pool

import o.lartifa.jam.database.{SocialPendingProfileRecord, SocialProfileRecord}
import o.lartifa.jam.llm.memory.social.{
  SocialAliasCodec,
  SocialDelta,
  SocialFactDraft,
  SocialKinds,
  SocialNameGuard,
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
 * 待认领人物草稿持久层：写入、合并认领与过期清理。
 * 从 [[SocialMemoryPool]] 拆出，避免主文件继续变长。
 */
private[pool] trait SocialPendingPool {
  protected def transactor: TransactorZIO

  def getProfile(qqId: Long): Task[Option[SocialProfileRecord]]

  def applyDelta(
    delta: SocialDelta,
    settings: SocialSettings,
    now: LocalDateTime = LocalDateTime.now(),
    botSelfId: Long = 0L,
    botName: String = "",
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): Task[Unit]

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
    rawDraft: SocialPendingDelta,
    now: LocalDateTime = LocalDateTime.now(),
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): Task[Unit] = {
    val chatType = Option(chat.chatType).map(_.trim).getOrElse("")
    val chatId = chat.chatId
    val guardedOpt = SocialNameGuard.sanitizePending(rawDraft, masterIds)
    val name = guardedOpt.map(_.name.trim.take(80)).getOrElse("")
    if (chatType.isEmpty || chatId <= 0 || name.length < 2 || guardedOpt.isEmpty) ZIO.unit
    else {
      val draft = guardedOpt.get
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
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): Task[Int] = {
    val keys = candidateNames
      .map(n => Option(n).map(_.trim).getOrElse(""))
      .filter(n => n.length >= 2 && !SocialNameGuard.isBlockedAddressName(n, qqId, masterIds))
      .map(_.toLowerCase)
      .toSet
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
            hasPreferred = existingProfile.exists(p =>
              SocialNameGuard.sanitizeDisplayName(p.preferredName, qqId, masterIds).isDefined,
            )
            _ <- ZIO.foreachDiscard(hits) { p =>
              val allAliases = SocialNameGuard.filterSafeAliases(
                p.name :: SocialAliasCodec.decode(p.aliases),
                qqId,
                masterIds,
              )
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
                preferredName =
                  if (hasPreferred) None else SocialNameGuard.sanitizeDisplayName(p.name, qqId, masterIds),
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
                _ <- applyDelta(
                  SocialDelta(profiles = List(profileDelta), relations = relDelta),
                  settings,
                  now,
                  masterIds = masterIds,
                )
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

  protected def guessKind(content: String): String = {
    val t = content.trim
    if (t.contains("称呼") || t.contains("叫") || t.contains("姐姐") || t.contains("哥哥") || t.contains("主人") || t.startsWith("称"))
      SocialKinds.Address
    else if (t.startsWith("亮点") || t.startsWith("擅长") || t.startsWith("长处")) SocialKinds.Merit
    else if (t.contains("觉得") || t.contains("印象") || t.contains("人设")) SocialKinds.Impression
    else SocialKinds.Preference
  }
}
