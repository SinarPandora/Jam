package o.lartifa.jam.llm.memory.preference

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.database.BotPreferenceRecord
import o.lartifa.jam.llm.memory.social.SocialPromptFormatter
import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import o.lartifa.jam.llm.{LlmChatConfig, OpenAiChatClient, OpenAiEmbeddingClient, PgVectorLiteral}
import o.lartifa.jam.pool.{BotPreferencePool, JamContext, SocialMemoryPool}
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.atomic.AtomicReference

/**
 * C 区喜好编排：先天同步、慢车道提炼、内存匹配、夜间衰减。
 */
class PreferenceMemoryService(
  pool: BotPreferencePool = BotPreferencePool.shared,
  socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[PreferenceMemoryService])

  private val cacheRef: AtomicReference[List[PreferenceMatcher.CachedPreference]] =
    new AtomicReference(Nil)

  private def settings: PreferenceSettings = cfg().topicCard.preference

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  def refreshCache(): Task[Unit] =
    pool
      .listActive()
      .map { rows =>
        cacheRef.set(
          rows.map { r =>
            PreferenceMatcher.CachedPreference(
              record = r,
              keywords = PreferenceTopicKey.decodeKeywords(r.keywords),
              embedding = None, // 向量走 A 区话题卡现成快照；库内向量仅供夜间/同步
            )
          },
        )
      }
      .unit
      .catchAll { err =>
        ZIO.succeed(logger.debug(s"喜好缓存刷新失败：${err.getMessage}"))
      }

  def snapshotCache(): List[PreferenceMatcher.CachedPreference] =
    Option(cacheRef.get()).getOrElse(Nil)

  def syncInnateFromPersona(personaFactsText: String): Task[Int] = {
    if (!settings.enabled) ZIO.succeed(0)
    else {
      val drafts = InnatePreferenceExtractor.extract(personaFactsText)
      val c = cfg()
      for {
        pairs <-
          if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank)
            ZIO.succeed(drafts.map(d => (d, Option.empty[String])))
          else
            ZIO.foreach(drafts) { d =>
              embedder
                .embed(d.topic.take(80))
                .map(arr => d -> (if (arr.isEmpty) None else Some(PgVectorLiteral.fromFloats(arr))))
                .catchAll(_ => ZIO.succeed(d -> None))
            }
        rows = pairs.map { case (d, emb) =>
          (
            d.topic,
            d.topicKey,
            d.valence,
            d.engagement,
            d.reason,
            PreferenceTopicKey.encodeKeywords(d.keywords),
            emb,
          )
        }
        n <- pool.replaceInnate(rows, now)
        _ <- refreshCache()
      } yield n
    }
  }.catchAll { err =>
    ZIO.succeed(logger.debug(s"先天喜好同步失败：${err.getMessage}")).as(0)
  }

  def observeBatch(lines: List[IncomingLine]): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else if (!lines.exists(_.isBot)) ZIO.unit
    else if (cfg().resolvedReflectApiKey.isBlank) ZIO.unit
    else {
      val usable = lines.filter(_.text.trim.nonEmpty)
      if (usable.isEmpty) ZIO.unit
      else {
        val s = settings
        for {
          existing <- pool.listActive()
          speakerIds = usable.filterNot(_.isBot).map(_.senderId).filter(_ > 0).distinct
          profiles <- socialPool.getProfiles(speakerIds)
          tones = profiles.values.toList.take(6).map { p =>
            val name =
              Option(p.preferredName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${p.qqId}")
            s"$name：${SocialPromptFormatter.describeTone(p.familiarity, p.affinity, p.stance)}"
          }
          prompt = PreferenceReflector.buildPrompt(usable, existing, tones)
          raw <- chatClient.complete(prompt.system, prompt.user, reflect = true)
          _ <- PreferenceReflector.parseDelta(raw, s) match {
            case None => ZIO.succeed(logger.debug("喜好慢车道解析失败，跳过"))
            case Some(batch) if batch.items.isEmpty => ZIO.unit
            case Some(batch) =>
              ZIO.foreachDiscard(batch.items) { item =>
                applyLearnedGuarded(item, existing, s)
              } *> refreshCache()
          }
        } yield ()
      }
    }
  }.catchAll { err =>
    ZIO.succeed(logger.debug(s"喜好慢车道失败：${err.getMessage}"))
  }

  private def applyLearnedGuarded(
    item: PreferenceDelta,
    existing: Seq[BotPreferenceRecord],
    s: PreferenceSettings,
  ): Task[Unit] = {
    val key = PreferenceTopicKey.of(item.topic)
    val lockedHit =
      existing.exists { r =>
        PreferenceOrigins.isLocked(r.origin) &&
        (PreferenceTopicKey.of(r.topic) == key ||
          PreferenceTopicKey.decodeKeywords(r.keywords).exists(k => k.equalsIgnoreCase(item.topic)))
      }
    if (lockedHit) ZIO.unit
    else {
      val embEffect: Task[Option[String]] = {
        val c = cfg()
        if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank) ZIO.succeed(None)
        else
          embedder
            .embed(item.topic.take(80))
            .map(arr => if (arr.isEmpty) None else Some(PgVectorLiteral.fromFloats(arr)))
            .catchAll(_ => ZIO.succeed(None))
      }
      for {
        emb <- embEffect
        _ <- pool.applyLearnedDelta(item, s, emb, now).unit
      } yield ()
    }
  }

  def matchForText(
    text: String,
    topicEmbedding: Option[Array[Float]] = None,
    limit: Int = 2,
  ): List[PreferenceMatch] = {
    val s = settings
    if (!s.enabled) Nil
    else
      PreferenceMatcher.matchText(
        text = text,
        cache = snapshotCache(),
        topicEmbedding = topicEmbedding,
        minSemanticScore = s.minSemanticScore,
        limit = limit,
      )
  }

  def buildPromptBits(
    text: String,
    topicEmbedding: Option[Array[Float]] = None,
  ): Option[String] = {
    val body = PreferencePromptFormatter.formatForPrompt(
      matchForText(text, topicEmbedding, limit = 2),
      settings.maxPromptChars,
    )
    Option(body).map(_.trim).filter(_.nonEmpty)
  }

  def buildJudgeHint(
    text: String,
    topicEmbedding: Option[Array[Float]] = None,
  ): String =
    PreferencePromptFormatter.formatJudgeHint(matchForText(text, topicEmbedding, limit = 1))

  def addMaster(
    stanceLabel: String,
    topic: String,
    reason: String,
  ): Task[String] = {
    val name = Option(topic).map(_.trim.take(80)).getOrElse("")
    if (name.length < 2) ZIO.succeed("请写上喜好主题")
    else {
      val (v, e) = PreferenceAxes.seedForLabel(stanceLabel)
      val why = PreferenceReflector.sanitizeReason(reason)
      for {
        existing <- pool.findByTopicKey(name)
        result <- existing match {
          case Some(old) if PreferenceOrigins.normalizeOrigin(old.origin) == PreferenceOrigins.Innate =>
            ZIO.succeed(s"「$name」是天生底盘，请改「2. 详细设定.txt」后执行 !R")
          case _ =>
            val embEffect: Task[Option[String]] = {
              val c = cfg()
              if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank) ZIO.succeed(None)
              else
                embedder
                  .embed(name)
                  .map(arr => if (arr.isEmpty) None else Some(PgVectorLiteral.fromFloats(arr)))
                  .catchAll(_ => ZIO.succeed(None))
            }
            for {
              emb <- embEffect
              _ <- pool.upsertMaster(name, v, e, why, List(name), emb, now)
              _ <- refreshCache()
            } yield s"已记下喜好「$name」：${PreferenceStance.label(PreferenceStance.fromAxes(v, e))}"
        }
      } yield result
    }
  }

  def forget(topic: String): Task[String] = {
    val name = Option(topic).map(_.trim).getOrElse("")
    if (name.length < 2) ZIO.succeed("请写上要忘掉的主题")
    else
      pool.suppressByTopic(name, settings.suppressTtlDays, now).flatMap {
        case None => ZIO.succeed(s"没有找到喜好「$name」")
        case Some(old) if PreferenceOrigins.normalizeOrigin(old.origin) == PreferenceOrigins.Innate =>
          ZIO.succeed(s"「$name」是天生底盘，请改「2. 详细设定.txt」后执行 !R")
        case Some(_) =>
          refreshCache().as(s"已忘掉喜好「$name」，暂时不会自动记回")
      }
  }

  def clearLearned(): Task[String] =
    pool.clearLearned().flatMap { n =>
      refreshCache().as {
        if (n <= 0) "没有后天养成可清"
        else s"已清掉 $n 条后天喜好"
      }
    }

  def listForMaster(): Task[String] =
    pool.listAllGrouped().map(PreferencePromptFormatter.formatList)

  def runNightlyMaintenance(): Task[Unit] =
    if (!settings.enabled) ZIO.unit
    else {
      for {
        decayed <- pool.decayLearned(settings.decayIdleDays, now)
        trimmed <- pool.trimLearnedOverMax(settings.maxLearned)
        expired <- pool.expireOldSuppressions(now)
        _ <- refreshCache()
        _ <- ZIO.succeed(
          logger.debug(s"喜好夜间整理：衰减 $decayed，裁剪 $trimmed，清理抑制 $expired"),
        )
      } yield ()
    }.catchAll { err =>
      ZIO.succeed(logger.debug(s"喜好夜间整理失败：${err.getMessage}"))
    }
}

object PreferenceMemoryService {
  lazy val shared: PreferenceMemoryService = new PreferenceMemoryService()
}
