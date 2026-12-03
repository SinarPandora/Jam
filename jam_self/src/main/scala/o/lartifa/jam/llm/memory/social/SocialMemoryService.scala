package o.lartifa.jam.llm.memory.social

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.database.{MessageRecord, SocialProfileRecord}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardBuffer}
import o.lartifa.jam.llm.{LlmChatConfig, OpenAiChatClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.api.GroupMemberInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, SocialMemoryPool}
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
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
  groupMembersLookup: Long => Task[List[GroupMemberInfo]] = SocialMemoryService.defaultGroupMembersLookup,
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
            .catchAll(_ => ZIO.succeed(Nil))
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
      for {
        _ <- pool.touchSpeaker(event.senderId, who, now).catchAll { err =>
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
          SocialReflector.parseDelta(raw, settings, allowedQqIds = Set(line.senderId)) match {
            case None => ZIO.succeed(logger.debug("社交快车道解析失败，跳过"))
            case Some(delta) if delta.profiles.isEmpty && delta.relations.isEmpty => ZIO.unit
            case Some(delta) =>
              val guarded =
                SocialScopeGuard.enforce(delta, chat, presentSpeakers = Set(line.senderId))
              pool.applyDelta(guarded, settings, now)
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
      val botIds = usable.filter(_.isBot).map(_.senderId).filter(_ > 0).toSet
      val speakerQqIds = usable.filterNot(_.isBot).map(_.senderId).filter(_ > 0).distinct
      if (usable.isEmpty || speakerQqIds.isEmpty || cfg().resolvedReflectApiKey.isBlank) ZIO.unit
      else {
        val s = settings
        val texts = usable.map(_.text)
        val tNow = now
        for {
          aliasProfiles <- pool.listRecentProfilesForAliasMatch(s.aliasMatchTopN).catchAll(_ => ZIO.succeed(Nil))
          atQqIds = SocialParticipantResolver.extractAtQqIds(texts, exclude = botIds)
          aliasQqIds = SocialParticipantResolver
            .matchAliases(texts, aliasProfiles, botId = 0L, speakerId = 0L)
            .filterNot(botIds.contains)
          knownIds = (speakerQqIds ++ atQqIds ++ aliasQqIds).filter(id => id > 0 && !botIds.contains(id)).distinct
          knownMap <- pool.getProfiles(knownIds)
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
          knownForPrompt = (knownIds.flatMap(knownMap.get) ++ memberProfiles).take(16)
          allowedQqIds = (knownIds ++ matchedMembers.map(_.userId)).toSet -- botIds
          prompt = SocialReflector.buildBatchPrompt(usable, knownForPrompt)
          raw <- chatClient.complete(prompt.system, prompt.user, reflect = true)
          _ <- SocialReflector.parseDelta(raw, s, allowedQqIds = allowedQqIds) match {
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
                  presentSpeakers = speakerQqIds.toSet,
                )
              for {
                _ <-
                  if (guarded.profiles.isEmpty && guarded.relations.isEmpty) ZIO.unit
                  else pool.applyDelta(guarded, s, tNow)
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
      val matchedQq =
        SocialParticipantResolver
          .resolveUniqueQqByNames(p.name :: p.aliases, profiles, members, botId = botId)
          .filterNot(botIds.contains)
      matchedQq match {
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
          if (p.introducerQq > 0 && p.introducerQq != qq && p.relationHint.trim.nonEmpty) {
            relOut += SocialScopeGuard.enforceRelation(
              SocialRelationDelta(p.introducerQq, qq, p.relationHint.trim, SocialKinds.SourceAuto),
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
  ): Task[Option[String]] = {
    if (!settings.enabled) ZIO.succeed(None)
    else {
      val s = settings
      for {
        aliasProfiles <- pool.listRecentProfilesForAliasMatch(s.aliasMatchTopN)
        resolved = SocialParticipantResolver.resolve(
          event = event,
          currentText = currentText,
          history = history,
          profiles = aliasProfiles,
          maxRelated = s.maxMentionedPeople,
        )
        pendingAll <- pool.listPending(chat).catchAll(_ => ZIO.succeed(Nil))
        mentionTexts = Option(currentText).toList ++ history.take(3).map(r => Option(r.message).getOrElse(""))
        pendingMentions = SocialParticipantResolver.matchPendingMentions(mentionTexts, pendingAll, limit = 2)
        introducerIds = pendingMentions.map(_.introducerQq).filter(_ > 0)
        ids = (resolved.speakerId :: resolved.relatedIds ++ introducerIds).filter(_ > 0).distinct
        profiles <- pool.getProfiles(ids)
        facts <- pool.listActiveFacts(ids, chat)
        relations <-
          pool.listRelationsAmong(
            resolved.speakerId :: resolved.relatedIds,
            s.relationMinEvidence,
            chat,
          )
        speakerProfile = profiles.get(resolved.speakerId)
        needFallback =
          speakerProfile.isEmpty ||
            facts.getOrElse(resolved.speakerId, Nil).isEmpty
        fallback <-
          if (!needFallback) ZIO.succeed(Nil)
          else loadTopicFallback(chat, speakerProfile, resolved.speakerId, s.topicFallbackCards)
        seat = SocialSeatContext(
          speaker = speakerProfile.map { p =>
            SocialPersonSeat(
              profile = p,
              facts = facts.getOrElse(p.qqId, Nil),
              isCurrentSpeaker = true,
            )
          },
          others = resolved.relatedIds.flatMap { id =>
            profiles.get(id).map { p =>
              SocialPersonSeat(
                profile = p,
                facts = facts.getOrElse(id, Nil),
                isCurrentSpeaker = false,
              )
            }
          },
          relations = relations,
          topicFallback = fallback,
          pendingMentions = pendingMentions,
          extraNamesByQq = profiles.iterator
            .flatMap { case (k, v) =>
              Option(v.preferredName).map(_.trim).filter(_.nonEmpty).map(k -> _)
            }
            .toMap,
        )
        body = SocialPromptFormatter.format(seat, s)
      } yield Option(body).map(_.trim).filter(_.nonEmpty)
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"社交座位图失败：${err.getMessage}")).as(None)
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
        .catchAll(_ => ZIO.succeed(Nil))
    }
  }

  def runNightlyMaintenance(): Task[Unit] =
    if (!settings.enabled) ZIO.unit
    else {
      for {
        collapsed <- pool.collapseAllNearDuplicateAutoFacts()
        expired <- pool.expireOldSuppressions(now)
        expiredPending <- pool.expireOldPending(settings.pendingTtlDays, now).catchAll(_ => ZIO.succeed(0))
        _ <- ZIO.succeed(
          logger.debug(s"社交夜间整理：折叠 $collapsed 条，清理过期抑制 $expired 条，过期未认领 $expiredPending 条"),
        )
      } yield ()
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"社交夜间整理失败：${err.getMessage}"))
    }
}

object SocialMemoryService {
  lazy val shared: SocialMemoryService = new SocialMemoryService()

  private[social] val defaultGroupMembersLookup: Long => Task[List[GroupMemberInfo]] = { groupId =>
    ZIO.attemptBlocking {
      Option(JamContext.apiClient)
        .map(_.getGroupMemberList(groupId).data)
        .getOrElse(Nil)
    }
  }
}
