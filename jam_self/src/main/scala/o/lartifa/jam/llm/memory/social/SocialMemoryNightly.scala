package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.pool.SocialMemoryPool
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime

/**
 * 社交夜间整理：从 [[SocialMemoryService]] 外移压行数。
 */
private[social] trait SocialMemoryNightly {
  protected def pool: SocialMemoryPool
  protected def chatClient: OpenAiChatClient
  protected def cfg: () => LLMChatConfig
  protected def settings: SocialSettings
  protected def now: LocalDateTime
  protected def logSocialDebug(msg: String): Unit

  /** 夜间全量：含 LLM 分桶压缩。 */
  def runNightlyMaintenance(): Task[Unit] =
    runMaintenance(includeLlmConsolidate = true, label = "夜间")

  /** 中午轻量：只做规则折叠 / 裁剪 / 过期，不跑 LLM 分桶压缩。 */
  def runLightMaintenance(): Task[Unit] =
    runMaintenance(includeLlmConsolidate = false, label = "中午")

  private def runMaintenance(includeLlmConsolidate: Boolean, label: String): Task[Unit] =
    if (!settings.enabled) ZIO.unit
    else {
      val s = settings
      for {
        retiredFacts <- pool.retireStaleAutoFacts(s, now)
        retiredRels <- pool.retireStaleRelations(s, now)
        collapsed <- pool.collapseAllNearDuplicateAutoFacts()
        consolidated <-
          if (includeLlmConsolidate) consolidateAllProfiles(now)
          else ZIO.succeed(0)
        trimmed <- pool.trimAllFactsOverBucketCap(s.maxFactsPerBucket)
        expired <- pool.expireOldSuppressions(now)
        expiredPending <- pool.expireOldPending(s.pendingTtlDays, now).orLogDefault("过期待认领人物清理失败", 0)
        _ <- ZIO.succeed(
          logSocialDebug(
            s"社交${label}整理：闲置遗忘事实 $retiredFacts 条、关系 $retiredRels 条，规则折叠 $collapsed 条，模型压缩 $consolidated 个桶，超限裁剪 $trimmed 条，清理过期抑制 $expired 条，过期未认领 $expiredPending 条",
          ),
        )
      } yield ()
    }.catchAll { err =>
      ZIO.succeed(logSocialDebug(s"社交${label}整理失败：${err.getMessage}"))
    }

  private[social] def consolidateAllProfiles(tNow: LocalDateTime): Task[Int] =
    if (cfg().resolvedReflectApiKey.isBlank) ZIO.succeed(0)
    else {
      pool
        .listRecentProfilesForAliasMatch(5000)
        .flatMap { profiles =>
          ZIO.foldLeft(profiles.map(_.qqId))(0) { (acc, qqId) =>
            consolidateProfileBuckets(qqId, tNow)
              .catchAll { err =>
                ZIO.succeed(logSocialDebug(s"社交夜间分桶整理 qq=$qqId 失败：${err.getMessage}")).as(0)
              }
              .map(acc + _)
          }
        }
    }

  private[social] def consolidateProfileBuckets(
    qqId: Long,
    tNow: LocalDateTime = now,
  ): Task[Int] =
    if (qqId <= 0 || !settings.enabled || cfg().resolvedReflectApiKey.isBlank) ZIO.succeed(0)
    else {
      val minFacts = settings.consolidateMinFacts
      pool.listActiveFactsForConsolidation(qqId).flatMap { facts =>
        val byBucket = SocialFactConsolidator.partitionByBucket(facts)
        val globalBucket = SocialFactConsolidator.BucketKey(SocialKinds.ScopeGlobal, "")
        val globalPart =
          byBucket.getOrElse(
            globalBucket,
            SocialFactConsolidator.BucketPartition(Nil, Nil),
          )

        val stepGlobal: Task[(Int, List[o.lartifa.jam.database.SocialProfileFactRecord])] =
          if (!SocialFactConsolidator.shouldConsolidateGlobal(globalPart.autoFacts, minFacts)) {
            ZIO.succeed((0, globalPart.masterFacts ++ globalPart.autoFacts))
          } else {
            val prompt =
              SocialFactConsolidator.buildGlobalPrompt(globalPart.autoFacts, globalPart.masterFacts)
            chatClient
              // 思考占用 completion 额度；768 易把 content 挤空，跟 reflect 默认留足余量
              .complete(prompt.system, prompt.user, maxTokensOverride = Some(2048), reflect = true)
              .flatMap { raw =>
                SocialFactConsolidator.parseAndValidateGlobal(
                  qqId = qqId,
                  raw = raw,
                  beforeAuto = globalPart.autoFacts,
                  masterReadOnly = globalPart.masterFacts,
                ) match {
                  case None =>
                    ZIO.succeed((0, globalPart.masterFacts ++ globalPart.autoFacts))
                  case Some(newDrafts) =>
                    val latestConfirmed =
                      globalPart.autoFacts
                        .flatMap(f => Option(f.lastConfirmedAt))
                        .sortBy(ts => (ts.toEpochSecond(java.time.ZoneOffset.UTC), ts.getNano))
                        .lastOption
                        .orElse(Some(tNow))
                    pool
                      .replaceBucketAutoFacts(
                        qqId = qqId,
                        bucket = globalBucket,
                        expectedReplacedIds = globalPart.autoFacts.map(_.id),
                        newDrafts = newDrafts,
                        now = tNow,
                        confirmedAt = latestConfirmed,
                      )
                      .as(1)
                      .flatMap { changed =>
                        pool.listActiveFactsForConsolidation(qqId).map { updated =>
                          val updatedGlobals =
                            SocialFactConsolidator
                              .partitionByBucket(updated)
                              .get(globalBucket)
                              .map(p => p.masterFacts ++ p.autoFacts)
                              .getOrElse(Nil)
                          (changed, updatedGlobals)
                        }
                      }
                }
              }
              .orLogDefault("全局事实压缩失败", (0, globalPart.masterFacts ++ globalPart.autoFacts))
          }

        stepGlobal.flatMap { case (globalChanged, globalReadOnly) =>
          val chatBuckets =
            byBucket.toList
              .filter { case (k, _) => k.scope == SocialKinds.ScopeChat }
              .sortBy { case (k, _) => k.sourceChat }

          ZIO
            .foldLeft(chatBuckets)(globalChanged) { case (acc, (bucket, part)) =>
              if (!SocialFactConsolidator.shouldConsolidateChat(part.autoFacts, globalReadOnly, minFacts)) {
                ZIO.succeed(acc)
              } else {
                val prompt =
                  SocialFactConsolidator.buildChatPrompt(
                    sourceChat = bucket.sourceChat,
                    chatAuto = part.autoFacts,
                    chatMaster = part.masterFacts,
                    globalReadOnly = globalReadOnly,
                  )
                chatClient
                  .complete(prompt.system, prompt.user, maxTokensOverride = Some(2048), reflect = true)
                  .flatMap { raw =>
                    SocialFactConsolidator.parseAndValidateChat(
                      qqId = qqId,
                      bucket = bucket,
                      raw = raw,
                      beforeAuto = part.autoFacts,
                      masterReadOnly = part.masterFacts,
                      globalReadOnly = globalReadOnly,
                    ) match {
                      case None => ZIO.succeed(acc)
                      case Some(newDrafts) =>
                        val latestConfirmed =
                          part.autoFacts
                            .flatMap(f => Option(f.lastConfirmedAt))
                            .sortBy(ts => (ts.toEpochSecond(java.time.ZoneOffset.UTC), ts.getNano))
                            .lastOption
                            .orElse(Some(tNow))
                        pool
                          .replaceBucketAutoFacts(
                            qqId = qqId,
                            bucket = bucket,
                            expectedReplacedIds = part.autoFacts.map(_.id),
                            newDrafts = newDrafts,
                            now = tNow,
                            confirmedAt = latestConfirmed,
                          )
                          .as(acc + 1)
                    }
                  }
                  .orLogDefault("会话事实压缩失败", acc)
              }
            }
        }
      }
    }
}
