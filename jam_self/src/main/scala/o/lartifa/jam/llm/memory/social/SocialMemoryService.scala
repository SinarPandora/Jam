package o.lartifa.jam.llm.memory.social

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardBuffer}
import o.lartifa.jam.llm.{LlmChatConfig, OpenAiChatClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, SocialMemoryPool}
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}

/**
 * B 区社交记忆编排：触达、快慢车道提炼、小饭桌召回、夜间整理。
 */
class SocialMemoryService(
  pool: SocialMemoryPool = SocialMemoryPool.shared,
  topicPool: ChatTopicCardPool = ChatTopicCardPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[SocialMemoryService])

  private def settings: SocialSettings = cfg().topicCard.social

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  def touchIncoming(event: ChatMessage): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else {
      val who =
        event.sender.card.map(_.trim).filter(_.nonEmpty)
          .orElse(event.sender.nickname.map(_.trim).filter(_.nonEmpty))
          .getOrElse("")
      pool.touchSpeaker(event.senderId, who, now).catchAll { err =>
        ZIO.succeed(logger.debug(s"社交触达失败：${err.getMessage}"))
      }
    }
  }

  def observeFastTurn(line: IncomingLine): Task[Unit] = {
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
            case Some(delta) => pool.applyDelta(delta, settings, now)
          }
        }
        .catchAll { err =>
          ZIO.succeed(logger.debug(s"社交快车道失败：${err.getMessage}"))
        }
    }
  }

  def observeBatch(lines: List[IncomingLine]): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else {
      val usable = lines.filter(l => TopicCardBuffer.isSubstantive(l.text))
      val humanQqIds = usable.filterNot(_.isBot).map(_.senderId).filter(_ > 0).distinct
      if (usable.isEmpty || humanQqIds.isEmpty || cfg().resolvedReflectApiKey.isBlank) ZIO.unit
      else {
        for {
          known <- pool.getProfiles(humanQqIds).map(_.values.toSeq)
          prompt = SocialReflector.buildBatchPrompt(usable, known)
          raw <- chatClient.complete(prompt.system, prompt.user, reflect = true)
          _ <- SocialReflector.parseDelta(raw, settings, allowedQqIds = humanQqIds.toSet) match {
            case None => ZIO.succeed(logger.debug("社交慢车道解析失败，跳过"))
            case Some(delta) if delta.profiles.isEmpty && delta.relations.isEmpty => ZIO.unit
            case Some(delta) => pool.applyDelta(delta, settings, now)
          }
        } yield ()
      }.catchAll { err =>
        ZIO.succeed(logger.debug(s"社交慢车道失败：${err.getMessage}"))
      }
    }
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
        ids = (resolved.speakerId :: resolved.relatedIds).filter(_ > 0).distinct
        profiles <- pool.getProfiles(ids)
        facts <- pool.listActiveFacts(ids)
        relations <- pool.listRelationsAmong(ids, s.relationMinEvidence)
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
        _ <- ZIO.succeed(
          logger.debug(s"社交夜间整理：折叠 $collapsed 条，清理过期抑制 $expired 条"),
        )
      } yield ()
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"社交夜间整理失败：${err.getMessage}"))
    }
}

object SocialMemoryService {
  lazy val shared: SocialMemoryService = new SocialMemoryService()
}
