package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.BotPreferenceRecord
import o.lartifa.jam.llm.memory.social.{SocialKinds, SocialNameGuard, SocialPromptFormatter}
import o.lartifa.jam.llm.memory.topic_card.{IncomingLine, TopicCardLoveKeep}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient, OpenAiEmbeddingClient, PgVectorLiteral}
import o.lartifa.jam.pool.{BotPreferencePool, SocialMemoryPool}
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * C 区喜好编排：先天同步、慢车道提炼、内存向量缓存匹配、夜间衰减。
 */
class PreferenceMemoryService(
  pool: BotPreferencePool = BotPreferencePool.shared,
  socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
) {
  private val cacheRef: AtomicReference[List[PreferenceMatcher.CachedPreference]] =
    new AtomicReference(Nil)

  private val embeddingByTopicKey: ConcurrentHashMap[String, Array[Float]] =
    new ConcurrentHashMap()

  private val LockedSemanticGuardThreshold: Double = 0.80

  private def settings: PreferenceSettings = cfg().topicCard.preference

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  def refreshCache(): Task[Unit] = {
    for {
      rows <- pool.listActive()
      dbEmbeddings <- pool.listActiveEmbeddingLiterals().orLogDefault("喜好向量缓存读取失败", Map.empty[String, String])
      _ <- ZIO.succeed {
        dbEmbeddings.foreach { case (k, raw) =>
          PgVectorLiteral.parseFloatsOpt(raw).foreach(vec => embeddingByTopicKey.put(k, vec))
        }
        cacheRef.set(
          rows.map { r =>
            PreferenceMatcher.CachedPreference(
              record = r,
              keywords = PreferenceTopicKey.decodeKeywords(r.keywords),
              embedding = Option(embeddingByTopicKey.get(r.topicKey)),
            )
          },
        )
      }
    } yield ()
  }.catchAll { err =>
    ZIO.logDebug(s"喜好缓存刷新失败：${err.getMessage}")
  }

  def snapshotCache(): List[PreferenceMatcher.CachedPreference] =
    Option(cacheRef.get()).getOrElse(Nil)

  /** 从内存缓存统计 (先天, 主人, 后天) 条数。 */
  def cachedOriginCounts(): (Int, Int, Int) = {
    val items = snapshotCache()
    val innate = items.count(c => PreferenceOrigins.normalizeOrigin(c.record.origin) == PreferenceOrigins.Innate)
    val master = items.count(c => PreferenceOrigins.normalizeOrigin(c.record.origin) == PreferenceOrigins.Master)
    val learned = items.count(c => PreferenceOrigins.normalizeOrigin(c.record.origin) == PreferenceOrigins.Learned)
    (innate, master, learned)
  }

  def syncInnateFromPersona(personaFactsText: String): Task[Int] = {
    if (!settings.enabled) ZIO.succeed(0)
    else {
      val drafts = InnatePreferenceExtractor.extract(personaFactsText)
      for {
        pairs <- ZIO.foreach(drafts) { d =>
          embedTopic(d.topic).map { case (lit, vec) =>
            vec.foreach(v => embeddingByTopicKey.put(d.topicKey, v))
            d -> lit
          }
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
    ZIO.logDebug(s"先天喜好同步失败：${err.getMessage}").as(0)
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
          profiles <- socialPool.getProfiles(speakerIds).orLogDefault("喜好慢车道读取人物档案失败", Map.empty)
          tones = profiles.values.toList.take(6).map { p =>
            val name =
              SocialNameGuard.sanitizeDisplayName(p.preferredName, p.qqId).getOrElse(s"用户${p.qqId}")
            val safeStance =
              if (SocialKinds.normalizeSource(p.stanceSource) == SocialKinds.SourceMaster) p.stance
              else SocialNameGuard.sanitizeStance(p.stance, p.qqId)
            s"$name：${SocialPromptFormatter.describeTone(p.familiarity, p.affinity, safeStance)}"
          }
          prompt = PreferenceReflector.buildPrompt(usable, existing, tones)
          raw <- chatClient.complete(prompt.system, prompt.user, reflect = true)
          _ <- PreferenceReflector.parseDelta(raw, s) match {
            case None => ZIO.logDebug("喜好慢车道解析失败，跳过")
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
    ZIO.logDebug(s"喜好慢车道失败：${err.getMessage}")
  }

  private def applyLearnedGuarded(
    item: PreferenceDelta,
    existing: Seq[BotPreferenceRecord],
    s: PreferenceSettings,
  ): Task[Unit] = {
    val key = PreferenceTopicKey.of(item.topic)
    val lockedByText =
      existing.exists { r =>
        PreferenceOrigins.isLocked(r.origin) &&
        (PreferenceTopicKey.of(r.topic) == key ||
          PreferenceTopicKey.decodeKeywords(r.keywords).exists { k =>
            k.equalsIgnoreCase(item.topic) ||
            (k.length >= 2 && item.topic.toLowerCase.contains(k.toLowerCase))
          })
      }
    if (lockedByText) ZIO.unit
    else {
      for {
        embPair <- embedTopic(item.topic)
        (embLit, embVec) = embPair
        lockedByVector = embVec.exists { vec =>
          snapshotCache().exists { c =>
            PreferenceOrigins.isLocked(c.record.origin) &&
            c.embedding.exists(PreferenceMatcher.cosine(vec, _) >= LockedSemanticGuardThreshold)
          }
        }
        _ <-
          if (lockedByVector) ZIO.unit
          else {
            embVec.foreach(v => embeddingByTopicKey.put(key, v))
            pool.applyLearnedDelta(item, s, embLit, now).unit
          }
      } yield ()
    }
  }

  private def embedTopic(topic: String): Task[(Option[String], Option[Array[Float]])] = {
    val c = cfg()
    if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank) ZIO.succeed((None, None))
    else
      embedder
        .embed(topic.take(80))
        .map { arr =>
          if (arr.isEmpty) (None, None)
          else (Some(PgVectorLiteral.fromFloats(arr)), Some(arr))
        }
        .orLogDefault("喜好主题向量计算失败", (None, None))
  }

  /** 当前缓存里「喜欢」条目的主题名和关键词，供写卡留词。 */
  def loveKeywords(): List[String] =
    TopicCardLoveKeep.loveWordsFrom(snapshotCache())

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
            for {
              embPair <- embedTopic(name)
              (embLit, embVec) = embPair
              _ = embVec.foreach(vec => embeddingByTopicKey.put(PreferenceTopicKey.of(name), vec))
              _ <- pool.upsertMaster(name, v, e, why, List(name), embLit, now)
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
        _ <- ZIO.logDebug(s"喜好夜间整理：衰减 $decayed，裁剪 $trimmed，清理抑制 $expired")
      } yield ()
    }.catchAll { err =>
      ZIO.logDebug(s"喜好夜间整理失败：${err.getMessage}")
    }
}

object PreferenceMemoryService {
  lazy val shared: PreferenceMemoryService = new PreferenceMemoryService()
}
