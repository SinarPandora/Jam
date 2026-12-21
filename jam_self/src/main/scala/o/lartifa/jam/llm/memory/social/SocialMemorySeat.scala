package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord, SocialProfileFactRecord, SocialProfileRecord}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, SocialMemoryPool}
import _root_.zio.{Task, ZIO}

/**
 * 社交座位图召回：从 [[SocialMemoryService]] 外移压行数。
 */
private[social] trait SocialMemorySeat {
  protected def pool: SocialMemoryPool
  protected def topicPool: ChatTopicCardPool
  protected def settings: SocialSettings
  protected def botSelfId: () => Long
  protected def botName: () => String
  protected def masterIds: () => Set[Long]
  protected def loadGroupMembers(groupId: Long): Task[List[GroupMemberInfo]]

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
      val praiseMode = SocialPraiseIntent.isPraiseRequest(text)
      val selfPraise = SocialPraiseIntent.isSelfPraise(text)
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
        allFacts <- pool.listActiveFacts(seatIds ++ Option(selfId).filter(_ > 0), chat)
        queryTexts =
          Option(currentText).toList ++ history.take(2).map(r => Option(r.message).getOrElse(""))
        normalFactsByQQ =
          allFacts.map { case (qq, list) =>
            qq -> list.filterNot(f => SocialKinds.normalizeKind(f.kind) == SocialKinds.Merit)
          }
        coldByQQ =
          normalFactsByQQ.map { case (qq, list) =>
            qq -> list.filter(f => SocialKinds.isCold(f.memoryTier))
          }
        wokenCold = SocialColdMatcher.matchColdFacts(coldByQQ, queryTexts, s.coldWakeupMaxPerPerson)
        facts =
          normalFactsByQQ.map { case (qq, list) =>
            val hot = list.filter(f => SocialKinds.isHot(f.memoryTier))
            val woken = wokenCold.getOrElse(qq, Nil)
            qq -> (hot ++ woken)
          }
        praiseTargetIds: Set[Long] =
          if (!praiseMode) Set.empty
          else if (selfPraise || resolved.relatedIds.isEmpty) Set(resolved.speakerId) ++ resolved.relatedIds
          else resolved.relatedIds.toSet
        meritsByQQ =
          if (!praiseMode) Map.empty[Long, List[SocialProfileFactRecord]]
          else
            allFacts.collect {
              case (qq, list) if praiseTargetIds.contains(qq) =>
                val sorted = list
                  .filter(f =>
                    SocialKinds.normalizeKind(f.kind) == SocialKinds.Merit &&
                      f.content.trim.nonEmpty,
                  )
                  .sortBy { f =>
                    val isMaster =
                      if (SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster) 0 else 1
                    val tierRank = if (SocialKinds.isHot(f.memoryTier)) 0 else 1
                    val ts = Option(f.lastConfirmedAt)
                    val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
                    val nano = ts.map(-_.getNano).getOrElse(0)
                    (isMaster, tierRank, -math.max(1, f.confirmCount), sec, nano, -f.id)
                  }
                  .take(3)
                qq -> sorted
            }
        wokenColdMerits =
          meritsByQQ.values.flatten.filter(f => SocialKinds.isCold(f.memoryTier)).toList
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
        masters = masterIds()
        rosterHint =
          if (chat.chatType == "group" && chat.chatId > 0)
            rosterIntent.flatMap {
              case SocialRosterQuery.Intent.OpenPickKnown =>
                // 句中已解析出第三人名：走座位图，不注入开放全池
                if (resolved.relatedIds.nonEmpty) None
                else {
                  val known = SocialRosterQuery.fromChatProfiles(allKnownForRoster, selfId, masters)
                  Some(
                    SocialRosterQuery.format(
                      SocialRosterQuery.Intent.OpenPickKnown,
                      known,
                      math.max(80, s.maxPromptChars),
                    ),
                  )
                }
              case intent =>
                val known = SocialRosterQuery.intersectKnownInGroup(allKnownForRoster, members, selfId, masters)
                Some(SocialRosterQuery.format(intent, known, math.max(80, s.maxPromptChars)))
            }
          else None
        cleanProfiles = profiles.map { case (qq, p) =>
          val safePref =
            SocialNameGuard.sanitizeDisplayName(p.preferredName, qq, masters).getOrElse("")
          val safeAliases =
            SocialAliasCodec.encode(
              SocialNameGuard.filterSafeAliases(SocialAliasCodec.decode(p.aliases), qq, masters),
            )
          val safeStance =
            if (SocialKinds.normalizeSource(p.stanceSource) == SocialKinds.SourceMaster) p.stance
            else SocialNameGuard.sanitizeStance(p.stance, qq, masters)
          qq -> p.copy(preferredName = safePref, aliases = safeAliases, stance = safeStance)
        }
        speakerProfile = cleanProfiles.get(resolved.speakerId)
        fallbackTargetId =
          if (praiseMode && resolved.relatedIds.nonEmpty && meritsByQQ.getOrElse(resolved.relatedIds.head, Nil).isEmpty)
            resolved.relatedIds.head
          else resolved.speakerId
        fallbackTargetProfile = cleanProfiles.get(fallbackTargetId)
        needFallback =
          (praiseMode && meritsByQQ.getOrElse(fallbackTargetId, Nil).isEmpty) ||
            speakerProfile.isEmpty ||
            facts.getOrElse(resolved.speakerId, Nil).isEmpty
        fallback <-
          if (!needFallback) ZIO.succeed(Nil)
          else loadTopicFallback(chat, fallbackTargetProfile, fallbackTargetId, s.topicFallbackCards)
        preferredNames =
          cleanProfiles.iterator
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
            cleanProfiles
              .get(selfId)
              .map { p =>
                val blocked = suppressByQQ.getOrElse(selfId, Nil)
                SocialAliasCodec
                  .decode(SocialAliasCodec.filterNotSuppressed(p.aliases, blocked))
              }
              .getOrElse(Nil)
          else Nil
        cleanFactsByQQ = allFacts.map { case (qq, list) =>
          qq -> list.filterNot(f =>
            SocialNameGuard.isUnsafeNamingFact(f.kind, f.content, qq, masters, f.source) ||
              SocialBanterGuard.isBotCriticismFact(f.kind, f.content, f.source, botName()),
          )
        }
        seat = SocialSeatContext(
          speaker = speakerProfile.map { p =>
            val blocked = suppressByQQ.getOrElse(p.qqId, Nil)
            SocialPersonSeat(
              profile = p.copy(aliases = SocialAliasCodec.filterNotSuppressed(p.aliases, blocked)),
              facts = facts.getOrElse(p.qqId, Nil).filterNot(f =>
                SocialNameGuard.isUnsafeNamingFact(f.kind, f.content, p.qqId, masters, f.source) ||
                  SocialBanterGuard.isBotCriticismFact(f.kind, f.content, f.source, botName()),
              ),
              isCurrentSpeaker = true,
              highlightedAliases = resolved.matchedAliasesByQQ
                .getOrElse(p.qqId, Nil)
                .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
                .filterNot(SocialNameGuard.isBlockedAddressName(_, p.qqId, masters)),
              suppressedAliases = blocked,
              merits = meritsByQQ.getOrElse(p.qqId, Nil),
            )
          },
          others = resolved.relatedIds.flatMap { id =>
            cleanProfiles.get(id).map { p =>
              val blocked = suppressByQQ.getOrElse(id, Nil)
              SocialPersonSeat(
                profile = p.copy(aliases = SocialAliasCodec.filterNotSuppressed(p.aliases, blocked)),
                facts = facts.getOrElse(id, Nil).filterNot(f =>
                  SocialNameGuard.isUnsafeNamingFact(f.kind, f.content, id, masters, f.source) ||
                    SocialBanterGuard.isBotCriticismFact(f.kind, f.content, f.source, botName()),
                ),
                isCurrentSpeaker = false,
                highlightedAliases = resolved.matchedAliasesByQQ
                  .getOrElse(id, Nil)
                  .filterNot(SocialAliasCodec.matchesSuppression(_, blocked))
                  .filterNot(SocialNameGuard.isBlockedAddressName(_, id, masters)),
                suppressedAliases = blocked,
                merits = meritsByQQ.getOrElse(id, Nil),
              )
            }
          },
          relations = relations.filterNot(r => SocialNameGuard.isUnsafeBotRelation(r.userA, r.userB, r.relation, selfId, masters, r.source, botName())),
          topicFallback = fallback,
          pendingMentions = pendingMentions.filterNot(p => SocialNameGuard.isBlockedAddressName(p.name, 0L, masters)),
          extraNamesByQQ = nameMap,
          selfFacts = if (selfId > 0) cleanFactsByQQ.getOrElse(selfId, Nil) else Nil,
          selfAliases = scrubbedSelfAliases,
          selfRelations = selfRelations.filterNot(r => SocialNameGuard.isUnsafeBotRelation(r.userA, r.userB, r.relation, selfId, masters, r.source, botName())),
          rosterHint = rosterHint,
          praiseMode = praiseMode,
          masterIds = masters,
        )
        body = SocialPromptFormatter.format(seat, s)
        renderedColdIds =
          (wokenCold.values.flatten ++ wokenColdMerits)
            .filter(f => body.contains(f.content.trim))
            .map(_.id)
            .toList
            .distinct
        _ <-
          if (renderedColdIds.isEmpty) ZIO.unit
          else
            pool
              .reinforceColdFacts(renderedColdIds, s)
              .catchAll(err => ZIO.logDebug(s"冷档案强化失败：${err.getMessage}"))
              .forkDaemon
              .unit
      } yield SocialSeatPrompt(
        body = Option(body).map(_.trim).filter(_.nonEmpty),
        preferredNamesByQQ = preferredNames,
        headerOverride =
          if (praiseMode && body.trim.nonEmpty) Some(SocialPromptFormatter.PraiseHeader)
          else None,
      )
    }.catchAll { err =>
      ZIO.logDebug(s"社交座位图失败：${err.getMessage}").as(SocialSeatPrompt())
    }
  }

  protected def loadTopicFallback(
    chat: ChatInfo,
    profile: Option[SocialProfileRecord],
    speakerId: Long,
    limit: Int,
  ): Task[List[ChatTopicCardRecord]] = {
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
}
