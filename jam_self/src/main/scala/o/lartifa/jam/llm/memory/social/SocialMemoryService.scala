package o.lartifa.jam.llm.memory.social

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.config.{BotConfig, JamConfig}
import o.lartifa.jam.database.{MessageRecord, SocialProfileRecord}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardBuffer}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, SocialMemoryPool}
import o.lartifa.jam.common.util.LoggedFallback.*
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.ConcurrentHashMap

/**
 * B 区社交记忆编排：触达、快慢车道提炼、小饭桌召回、夜间整理。
 */
class SocialMemoryService(
  pool: SocialMemoryPool = SocialMemoryPool.shared,
  topicPool: ChatTopicCardPool = ChatTopicCardPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
  groupMembersLookup: Long => Task[List[GroupMemberInfo]] = SocialMemoryService.defaultGroupMembersLookup,
  botSelfId: () => Long = SocialMemoryService.defaultBotSelfId,
  botName: () => String = SocialMemoryService.defaultBotName,
  masterIds: () => Set[Long] = SocialMemoryService.defaultMasterIds,
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[SocialMemoryService])

  private val memberCache: ConcurrentHashMap[Long, (Long, List[GroupMemberInfo])] = new ConcurrentHashMap()

  private def settings: SocialSettings = cfg().topicCard.social

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  private def loadGroupMembers(groupId: Long): Task[List[GroupMemberInfo]] =
    if (groupId <= 0) ZIO.succeed(Nil)
    else {
      val current = nowMs()
      val ttl = math.max(1_000L, settings.groupMemberCacheTtlMs)
      Option(memberCache.get(groupId)) match {
        case Some((fetchedAt, cached)) if current - fetchedAt < ttl =>
          ZIO.succeed(cached)
        case _ =>
          groupMembersLookup(groupId)
            .tap(list => ZIO.succeed(if (list.nonEmpty) memberCache.put(groupId, (current, list))))
            .orLogDefault("群成员列表读取失败", Nil)
      }
    }

  def touchIncoming(event: ChatMessage): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else {
      val who =
        event.sender.card.map(_.trim).filter(_.nonEmpty)
          .orElse(event.sender.nickname.map(_.trim).filter(_.nonEmpty))
          .getOrElse("")
      val candidateNames =
        (event.sender.card.toList ++ event.sender.nickname.toList ++
          SocialParticipantResolver.extractSelfIntroNames(Option(event.message).getOrElse("")))
          .map(_.trim)
          .filter(_.length >= 2)
          .distinct
      val chat = ChatInfo(event)
      val selfId = math.max(0L, botSelfId())
      val name = Option(botName()).map(_.trim).filter(_.nonEmpty).getOrElse("")
      for {
        _ <- pool
          .touchSpeaker(
            event.senderId,
            who,
            now,
            botSelfId = selfId,
            botName = name,
            maxAliases = settings.maxAliasesPerPerson,
          )
          .catchAll { err =>
            ZIO.succeed(logger.debug(s"社交触达失败：${err.getMessage}"))
          }
        _ <-
          if (candidateNames.isEmpty) ZIO.unit
          else
            pool
              .claimPendingForSpeaker(chat, event.senderId, candidateNames, settings, now)
              .catchAll(err => ZIO.succeed(logger.debug(s"待认领人物合并失败：${err.getMessage}")).as(0))
              .unit
      } yield ()
    }
  }

  def observeFastTurn(line: IncomingLine): Task[Unit] =
    observeFastTurn(ChatInfo.None, line)

  def observeFastTurn(chat: ChatInfo, line: IncomingLine): Task[Unit] = {
    if (!settings.enabled || !SocialFastDetector.shouldFastLane(line.text)) ZIO.unit
    else if (cfg().resolvedReflectApiKey.isBlank) ZIO.unit
    else {
      val prompt = SocialReflector.buildFastPrompt(line)
      chatClient
        .complete(prompt.system, prompt.user, reflect = true)
        .flatMap { raw =>
          SocialReflector.parseDelta(raw, settings, allowedQQIds = Set(line.senderId)) match {
            case None => ZIO.succeed(logger.debug("社交快车道解析失败，跳过"))
            case Some(delta) if delta.profiles.isEmpty && delta.relations.isEmpty => ZIO.unit
            case Some(delta) =>
              val selfId = math.max(0L, botSelfId())
              val guarded =
                SocialScopeGuard.enforce(
                  delta,
                  chat,
                  presentSpeakers = Set(line.senderId).filter(_ != selfId),
                  botSelfId = selfId,
                  botName = botName(),
                  masterPresent = masterIds().contains(line.senderId),
                )
              pool.applyDelta(guarded, settings, now, botSelfId = selfId, botName = botName())
          }
        }
        .catchAll { err =>
          ZIO.succeed(logger.debug(s"社交快车道失败：${err.getMessage}"))
        }
    }
  }

  def observeBatch(lines: List[IncomingLine]): Task[Unit] =
    observeBatch(ChatInfo.None, lines)

  def observeBatch(chat: ChatInfo, lines: List[IncomingLine]): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else {
      val usable = lines.filter(l => TopicCardBuffer.isSubstantive(l.text))
      val fixedBotId = math.max(0L, botSelfId())
      val botIds =
        (usable.filter(_.isBot).map(_.senderId).filter(_ > 0).toSet + fixedBotId).filter(_ > 0)
      val speakerQQIds =
        usable
          .filterNot(_.isBot)
          .map(_.senderId)
          .filter(id => id > 0 && !botIds.contains(id))
          .distinct
      if (usable.isEmpty || speakerQQIds.isEmpty || cfg().resolvedReflectApiKey.isBlank) ZIO.unit
      else {
        val s = settings
        val texts = usable.map(_.text)
        val tNow = now
        val masters = masterIds()
        val masterPresent = speakerQQIds.exists(masters.contains)
        val name = Option(botName()).map(_.trim).filter(_.nonEmpty).getOrElse("")
        for {
          aliasProfiles <- pool.listRecentProfilesForAliasMatch(s.aliasMatchTopN).orLogDefault("别名匹配档案读取失败", Nil)
          atQQIds = SocialParticipantResolver.extractAtQQIds(texts, exclude = botIds)
          aliasQQIds = SocialParticipantResolver
            .matchAliases(texts, aliasProfiles, botId = fixedBotId, speakerId = 0L)
            .filterNot(botIds.contains)
          knownIds = (speakerQQIds ++ atQQIds ++ aliasQQIds).filter(id => id > 0 && !botIds.contains(id)).distinct
          knownMap <- pool.getProfiles(knownIds ++ Option(fixedBotId).filter(_ > 0))
          members <-
            if (chat.chatType == "group" && chat.chatId > 0) loadGroupMembers(chat.chatId)
            else ZIO.succeed(Nil)
          matchedMembers = SocialParticipantResolver.matchGroupMembers(
            texts = texts,
            members = members,
            excludeIds = botIds ++ knownMap.keySet,
          )
          memberProfiles = matchedMembers.map { m =>
            SocialProfileRecord(
              qqId = m.userId,
              preferredName = m.displayName.take(80),
              aliases = SocialAliasCodec.encode(List(m.card, m.nickname)),
              familiarity = 10,
              affinity = 0,
              stance = "",
              stanceSource = SocialKinds.SourceAuto,
              interactionCount = 0,
              lastSeenAt = tNow,
              updatedAt = tNow,
            )
          }
          botSelfCard =
            if (fixedBotId <= 0) Nil
            else
              knownMap
                .get(fixedBotId)
                .orElse(
                  Some(
                    SocialProfileRecord(
                      qqId = fixedBotId,
                      preferredName = name,
                      aliases = "",
                      familiarity = 100,
                      affinity = 0,
                      stance = "",
                      stanceSource = SocialKinds.SourceMaster,
                      interactionCount = 0,
                      lastSeenAt = tNow,
                      updatedAt = tNow,
                    ),
                  ),
                )
                .toList
          knownForPrompt =
            (botSelfCard ++ knownIds.flatMap(knownMap.get) ++ memberProfiles).take(16)
          otherKnownNames =
            (knownIds.flatMap(knownMap.get) ++ memberProfiles)
              .flatMap(p => Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases))
              .map(_.trim)
              .filter(_.nonEmpty)
              .toSet
          // 允许写 Bot 自我档案与关系，但仍排除其他误判 id
          allowedQQIds =
            (knownIds ++ matchedMembers.map(_.userId) ++ Option(fixedBotId).filter(_ > 0)).toSet
          speakerFactsByQQ <- pool
            .listActiveFacts(speakerQQIds, chat)
            .orLogDefault("说话人有效事实读取失败", Map.empty[Long, List[o.lartifa.jam.database.SocialProfileFactRecord]])
          prompt = SocialReflector.buildBatchPrompt(
            usable,
            knownForPrompt,
            botSelfId = fixedBotId,
            activeFactsByQQ = speakerFactsByQQ,
          )
          raw <- chatClient.complete(prompt.system, prompt.user, reflect = true)
          _ <- SocialReflector.parseDelta(raw, s, allowedQQIds = allowedQQIds) match {
            case None => ZIO.succeed(logger.debug("社交慢车道解析失败，跳过"))
            case Some(delta)
                if delta.profiles.isEmpty && delta.relations.isEmpty && delta.pendingPeople.isEmpty =>
              ZIO.unit
            case Some(delta) =>
              val (resolvedProfiles, resolvedRelations, unresolvedPending) =
                resolvePendingAgainstKnown(
                  delta.pendingPeople,
                  aliasProfiles,
                  members,
                  botIds,
                  chat,
                )
              val mergedDelta = SocialDelta(
                profiles = delta.profiles ++ resolvedProfiles,
                relations = delta.relations ++ resolvedRelations,
              )
              val guarded =
                SocialScopeGuard.enforce(
                  mergedDelta,
                  chat,
                  presentSpeakers = speakerQQIds.toSet,
                  botSelfId = fixedBotId,
                  botName = name,
                  masterPresent = masterPresent,
                  otherKnownNames = otherKnownNames,
                )
              for {
                _ <-
                  if (guarded.profiles.isEmpty && guarded.relations.isEmpty) ZIO.unit
                  else
                    pool.applyDelta(
                      guarded,
                      s,
                      tNow,
                      botSelfId = fixedBotId,
                      botName = name,
                    )
                _ <- ZIO.foreachDiscard(unresolvedPending) { p =>
                  pool
                    .upsertPending(chat, p, tNow)
                    .catchAll(err => ZIO.succeed(logger.debug(s"写入待认领人物失败：${err.getMessage}")))
                }
              } yield ()
          }
        } yield ()
      }.catchAll { err =>
        ZIO.succeed(logger.debug(s"社交慢车道失败：${err.getMessage}"))
      }
    }
  }

  private def resolvePendingAgainstKnown(
    pending: List[SocialPendingDelta],
    profiles: Seq[SocialProfileRecord],
    members: Seq[GroupMemberInfo],
    botIds: Set[Long],
    chat: ChatInfo,
  ): (List[SocialProfileDelta], List[SocialRelationDelta], List[SocialPendingDelta]) = {
    val profOut = List.newBuilder[SocialProfileDelta]
    val relOut = List.newBuilder[SocialRelationDelta]
    val restOut = List.newBuilder[SocialPendingDelta]
    val botId = botIds.headOption.getOrElse(0L)
    val chatKey = SocialScopeGuard.chatKey(chat)
    pending.foreach { p =>
      val matchedQQ =
        SocialParticipantResolver
          .resolveUniqueQQByNames(p.name :: p.aliases, profiles, members, botId = botId)
          .filterNot(botIds.contains)
      matchedQQ match {
        case Some(qq) =>
          // 旁人介绍的听闻默认仅本群，避免跨群传闲话
          val factDrafts = p.facts.map { c =>
            SocialScopeGuard.forceChatScope(
              SocialFactDraft(qq, SocialKinds.Impression, c, SocialKinds.SourceAuto),
              chatKey,
            )
          }
          profOut += SocialProfileDelta(
            qqId = qq,
            preferredName = Option(p.name).map(_.trim).filter(_.nonEmpty),
            addAliases = (p.name :: p.aliases).distinct,
            facts = factDrafts,
          )
          if (p.introducerQQ > 0 && p.introducerQQ != qq && p.relationHint.trim.nonEmpty) {
            relOut += SocialScopeGuard.enforceRelation(
              SocialRelationDelta(p.introducerQQ, qq, p.relationHint.trim, SocialKinds.SourceAuto),
              chatKey,
            )
          }
        case None =>
          restOut += p
      }
    }
    (profOut.result(), relOut.result(), restOut.result())
  }

  def buildSeatMap(
    chat: ChatInfo,
    event: ChatMessage,
    history: Seq[MessageRecord],
    currentText: String,
  ): Task[SocialSeatPrompt] = {
    if (!settings.enabled) ZIO.succeed(SocialSeatPrompt())
    else {
      val s = settings
      val selfId = math.max(0L, botSelfId())
      val text = Option(currentText).getOrElse("")
      val rosterIntent = SocialRosterQuery.detect(text)
      val mentionQueries = SocialParticipantResolver.extractMentionQueryNames(text)
      val historySpeakerIds =
        history.iterator.map(_.senderId).filter(_ > 0).toList ++
          Option(event.senderId).filter(_ > 0).toList
      for {
        recentAliasProfiles <- pool.listRecentProfilesForAliasMatch(s.aliasMatchTopN)
        // 点名句式时拉全量档案，避免单字外号人不在近期 topN 里漏座
        aliasProfiles <-
          if (mentionQueries.isEmpty) ZIO.succeed(recentAliasProfiles)
          else pool.listAllProfiles().orLogDefault("点名全量档案读取失败", recentAliasProfiles)
        resolved = SocialParticipantResolver.resolve(
          event = event,
          currentText = currentText,
          history = history,
          profiles = aliasProfiles,
          maxRelated = s.maxMentionedPeople,
        )
        pendingAll <- pool.listPending(chat).orLogDefault("待认领人物读取失败", Nil)
        mentionTexts = Option(currentText).toList ++ history.take(3).map(r => Option(r.message).getOrElse(""))
        pendingMentions = SocialParticipantResolver.matchPendingMentions(mentionTexts, pendingAll, limit = 2)
        introducerIds = pendingMentions.map(_.introducerQQ).filter(_ > 0)
        seatIds = (resolved.speakerId :: resolved.relatedIds ++ introducerIds).filter(_ > 0).distinct
        // 对话行标签也要盖过历史里其他人的群名片，故一并拉档案
        nameIds = (seatIds ++ historySpeakerIds ++ Option(selfId).filter(_ > 0)).distinct
        profiles <- pool.getProfiles(nameIds)
        suppressByQQ <- pool.listActiveSuppressionTerms(seatIds ++ Option(selfId).filter(_ > 0))
        facts <- pool.listActiveFacts(seatIds ++ Option(selfId).filter(_ > 0), chat)
        relations <-
          pool.listRelationsAmong(
            resolved.speakerId :: resolved.relatedIds,
            s.relationMinEvidence,
            chat,
          )
        selfRelations <-
          if (selfId <= 0) ZIO.succeed(Nil)
          else
            pool
              .listRelationsFor(selfId, chat)
              .map(
                _.filter(r =>
                  (SocialKinds.normalizeSource(r.source) == SocialKinds.SourceMaster ||
                    r.evidenceCount >= s.relationMinEvidence) &&
                    (seatIds.contains(r.userA) || seatIds.contains(r.userB)),
                ),
              )
              .orLogDefault("读取与机器人的关系失败", Nil)
        members <-
          rosterIntent match {
            case Some(intent)
                if intent != SocialRosterQuery.Intent.OpenPickKnown &&
                  chat.chatType == "group" && chat.chatId > 0 =>
              loadGroupMembers(chat.chatId)
            case _ => ZIO.succeed(Nil)
          }
        allKnownForRoster <-
          rosterIntent match {
            case Some(SocialRosterQuery.Intent.OpenPickKnown)
                if chat.chatType == "group" && chat.chatId > 0 && resolved.relatedIds.isEmpty =>
              pool
                .listQqIdsKnownInChat(chat)
                .flatMap(ids => pool.getProfiles(ids))
                .map(_.values.toList)
                .orLogDefault("花名册已知人物读取失败", Nil)
            case Some(_) if chat.chatType == "group" && chat.chatId > 0 =>
              pool.listAllProfiles().orLogDefault("花名册全量档案读取失败", aliasProfiles)
            case _ => ZIO.succeed(Nil)
          }
        rosterHint =
          if (chat.chatType == "group" && chat.chatId > 0)
            rosterIntent.flatMap {
              case SocialRosterQuery.Intent.OpenPickKnown =>
                // 句中已解析出第三人名：走座位图，不注入开放全池
                if (resolved.relatedIds.nonEmpty) None
                else {
                  val known = SocialRosterQuery.fromChatProfiles(allKnownForRoster, selfId)
                  Some(
                    SocialRosterQuery.format(
                      SocialRosterQuery.Intent.OpenPickKnown,
                      known,
                      math.max(80, s.maxPromptChars),
                    ),
                  )
                }
              case intent =>
                val known = SocialRosterQuery.intersectKnownInGroup(allKnownForRoster, members, selfId)
                Some(SocialRosterQuery.format(intent, known, math.max(80, s.maxPromptChars)))
            }
          else None
        speakerProfile = profiles.get(resolved.speakerId)
        needFallback =
          speakerProfile.isEmpty ||
            facts.getOrElse(resolved.speakerId, Nil).isEmpty
        fallback <-
          if (!needFallback) ZIO.succeed(Nil)
          else loadTopicFallback(chat, speakerProfile, resolved.speakerId, s.topicFallbackCards)
        preferredNames =
          profiles.iterator
            .flatMap { case (k, v) =>
              Option(v.preferredName).map(_.trim).filter(_.nonEmpty).map(k -> _)
            }
            .toMap ++
            (if (selfId > 0)
               Map(selfId -> Option(botName()).map(_.trim).filter(_.nonEmpty).getOrElse("你"))
             else Map.empty)
        nameMap = preferredNames
        scrubbedSelfAliases =
          if (selfId > 0)
            profiles
              .get(selfId)
              .map { p =>
                val blocked = suppressByQQ.getOrElse(selfId, Nil)
                SocialAliasCodec
                  .decode(SocialAliasCodec.filterNotSuppressed(p.aliases, blocked))
              }
              .getOrElse(Nil)
          else Nil
        seat = SocialSeatContext(
          speaker = speakerProfile.map { p =>
            val blocked = suppressByQQ.getOrElse(p.qqId, Nil)
            SocialPersonSeat(
              profile = p.copy(aliases = SocialAliasCodec.filterNotSuppressed(p.aliases, blocked)),
              facts = facts.getOrElse(p.qqId, Nil),
              isCurrentSpeaker = true,
              highlightedAliases = resolved.matchedAliasesByQQ
                .getOrElse(p.qqId, Nil)
                .filterNot(SocialAliasCodec.matchesSuppression(_, blocked)),
              suppressedAliases = blocked,
            )
          },
          others = resolved.relatedIds.flatMap { id =>
            profiles.get(id).map { p =>
              val blocked = suppressByQQ.getOrElse(id, Nil)
              SocialPersonSeat(
                profile = p.copy(aliases = SocialAliasCodec.filterNotSuppressed(p.aliases, blocked)),
                facts = facts.getOrElse(id, Nil),
                isCurrentSpeaker = false,
                highlightedAliases = resolved.matchedAliasesByQQ
                  .getOrElse(id, Nil)
                  .filterNot(SocialAliasCodec.matchesSuppression(_, blocked)),
                suppressedAliases = blocked,
              )
            }
          },
          relations = relations,
          topicFallback = fallback,
          pendingMentions = pendingMentions,
          extraNamesByQQ = nameMap,
          selfFacts = if (selfId > 0) facts.getOrElse(selfId, Nil) else Nil,
          selfAliases = scrubbedSelfAliases,
          selfRelations = selfRelations,
          rosterHint = rosterHint,
        )
        body = SocialPromptFormatter.format(seat, s)
      } yield SocialSeatPrompt(
        body = Option(body).map(_.trim).filter(_.nonEmpty),
        preferredNamesByQQ = preferredNames,
      )
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"社交座位图失败：${err.getMessage}")).as(SocialSeatPrompt())
    }
  }

  private def loadTopicFallback(
    chat: ChatInfo,
    profile: Option[o.lartifa.jam.database.SocialProfileRecord],
    speakerId: Long,
    limit: Int,
  ): Task[List[o.lartifa.jam.database.ChatTopicCardRecord]] = {
    val n = math.max(0, limit)
    if (n == 0) ZIO.succeed(Nil)
    else {
      val needles =
        profile
          .map { p =>
            (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases))
              .map(_.trim)
              .filter(_.nonEmpty)
          }
          .getOrElse(Nil)
          .distinct
      topicPool
        .listLatest(chat, math.max(8, n * 4))
        .map { cards =>
          cards.iterator
            .filter { c =>
              val people = Option(c.participants).getOrElse("")
              needles.exists(people.contains) || people.contains(speakerId.toString)
            }
            .take(n)
            .toList
        }
        .orLogDefault("按人物检索话题卡失败", Nil)
    }
  }

  def runNightlyMaintenance(): Task[Unit] =
    if (!settings.enabled) ZIO.unit
    else {
      val s = settings
      for {
        retiredFacts <- pool.retireStaleAutoFacts(s, now)
        retiredRels <- pool.retireStaleRelations(s, now)
        collapsed <- pool.collapseAllNearDuplicateAutoFacts()
        consolidated <- consolidateAllProfiles(now)
        trimmed <- pool.trimAllFactsOverBucketCap(s.maxFactsPerBucket)
        expired <- pool.expireOldSuppressions(now)
        expiredPending <- pool.expireOldPending(s.pendingTtlDays, now).orLogDefault("过期待认领人物清理失败", 0)
        _ <- ZIO.succeed(
          logger.debug(
            s"社交夜间整理：闲置遗忘事实 $retiredFacts 条、关系 $retiredRels 条，规则折叠 $collapsed 条，模型压缩 $consolidated 个桶，超限裁剪 $trimmed 条，清理过期抑制 $expired 条，过期未认领 $expiredPending 条",
          ),
        )
      } yield ()
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"社交夜间整理失败：${err.getMessage}"))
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
                ZIO.succeed(logger.debug(s"社交夜间分桶整理 qq=$qqId 失败：${err.getMessage}")).as(0)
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
              .complete(prompt.system, prompt.user, maxTokensOverride = Some(768), reflect = true)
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
                  .complete(prompt.system, prompt.user, maxTokensOverride = Some(768), reflect = true)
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

object SocialMemoryService {
  lazy val shared: SocialMemoryService = new SocialMemoryService()

  private[social] val defaultBotSelfId: () => Long = () =>
    try BotConfig.qID
    catch { case _: Throwable => 0L }

  private[social] val defaultBotName: () => String = () =>
    try JamConfig.config.name
    catch { case _: Throwable => "你" }

  private[social] val defaultMasterIds: () => Set[Long] = () =>
    try JamConfig.config.forMaster.masterList.toSet
    catch { case _: Throwable => Set.empty }

  private[social] val defaultGroupMembersLookup: Long => Task[List[GroupMemberInfo]] = { groupId =>
    ZIO.attemptBlocking {
      Option(JamContext.apiClient)
        .map(_.getGroupMemberList(groupId).data)
        .getOrElse(Nil)
    }
  }
}
