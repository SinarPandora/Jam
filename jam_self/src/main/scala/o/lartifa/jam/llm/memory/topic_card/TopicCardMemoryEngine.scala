package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.gate.TopicShiftSilence
import o.lartifa.jam.llm.memory.net_sense.{NetSenseFastDetector, NetSenseMemoryService, NetSensePromptFormatter}
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferencePromptFormatter, PreferenceStance}
import o.lartifa.jam.llm.memory.social.{
  SocialFastDetector,
  SocialKinds,
  SocialMemoryService,
  SocialNameGuard,
  SocialPromptFormatter,
  SocialSeatPrompt,
}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient, OpenAiEmbeddingClient, PgVectorLiteral, TopicStallTracker}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, SocialMemoryPool}
import _root_.zio.{Duration, Semaphore, Task, UIO, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}
import java.util.concurrent.ConcurrentHashMap

/**
 * 单表滚动群话题卡引擎：旁听攒批 + reflect 切题 + 混合召回 / 时间段直查。
 * 第三期同时编排 B 区社交与 C 区喜好；第四期挂 D 区网感近景与快车道。
 */
final class TopicCardMemoryEngine(
  protected val pool: ChatTopicCardPool = ChatTopicCardPool.shared,
  protected val embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  protected val chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  protected val buffer: TopicCardBuffer = TopicCardBuffer.shared,
  protected val social: SocialMemoryService = SocialMemoryService.shared,
  protected val preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  protected val netSense: NetSenseMemoryService = NetSenseMemoryService.shared,
  protected val socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  protected val cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  protected val nowMs: () => Long = () => System.currentTimeMillis(),
  protected val topicShiftSilence: TopicShiftSilence = TopicShiftSilence.shared,
) extends MemoryEngine with TopicCardEngineWrite {

  protected val chatLocks: ConcurrentHashMap[String, Semaphore] = new ConcurrentHashMap()
  protected val latestTopicByChat: ConcurrentHashMap[String, ActiveTopicSnapshot] = new ConcurrentHashMap()

  private def settings: TopicCardSettings = cfg().topicCard

  override def handlesSocialMemory: Boolean = true

  def dialogueContextSize: Int = math.max(1, settings.contextSize)

  def loadForPrompt(chat: ChatInfo, event: ChatMessage): Task[MemoryPromptBits] =
    loadForPrompt(chat, event, recentLines = Nil, currentText = Option(event.message).getOrElse(""))

  override def loadForPrompt(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
  ): Task[MemoryPromptBits] =
    loadForPrompt(chat, event, recentLines, currentText, history = Nil)

  override def loadForPrompt(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
    history: Seq[MessageRecord],
  ): Task[MemoryPromptBits] = {
    val s = settings
    val now = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())
    val topicEffect: Task[MemoryPromptBits] =
      RecapIntentParser.detect(currentText, now) match {
        case Some(range) =>
          pool
            .listByTimeRange(chat, range.start, range.end, s.recapMaxCards)
            .map { cards =>
              val formatted = TopicCardRanker.formatCardsForPrompt(cards, now, s.recapMaxPromptChars)
              // 保留空态占位，避免 ChatPromptBuilder.optionalBlock 把回顾提示头整块吞掉
              val body = if (formatted.nonEmpty) formatted else "(该时段暂无话题记录)"
              MemoryPromptBits(
                eventMemory = body,
                eventHeaderOverride = Some(
                  s"本群${range.label}的话题记录（对方明确要求总结或回顾，请直接根据这些记录自然概括，不要回避或推脱；如果记录为空就如实说没印象）：",
                ),
                isRecap = true,
                recapMaxTokens = Some(s.recapMaxTokens),
                recapMaxChars = Some(s.recapMaxChars),
              )
            }
            .catchAll { err =>
              ZIO.logDebug(s"topic_card 时间段回顾失败：${err.getMessage}").as(MemoryPromptBits())
            }
        case None =>
          loadSemanticOrLatest(chat, recentLines, currentText, now, s)
      }
    val socialEffect: Task[SocialSeatPrompt] =
      social.buildSeatMap(chat, event, history, currentText)
    val prefEffect: Task[Option[String]] =
      ZIO.succeed {
        val snap = freshSnapshot(chat, s)
        val matchText =
          (recentLines.takeRight(2) :+ Option(currentText).getOrElse(""))
            .map(_.trim)
            .filter(_.nonEmpty)
            .mkString("\n")
        preference.buildPromptBits(matchText, snap.flatMap(_.embedding))
      }
    val netSenseEffect: Task[Option[String]] =
      netSense.buildPromptBits(chat, recentLines, currentText)

    for {
      _ <- drainAndFlush(chat, s.drainTimeoutMs).orLogDefault("开口前冲刷话题卡失败", ())
      packed <- topicEffect.zipPar(socialEffect.zipPar(prefEffect.zipPar(netSenseEffect)))
      (topicBits, (socialPack, (prefBody, netSenseBody))) = packed
    } yield topicBits.copy(
      socialMemory = socialPack.body,
      socialHeaderOverride =
        socialPack.body.map(_ => socialPack.headerOverride.getOrElse(SocialPromptFormatter.DefaultHeader)),
      preferredNamesByQQ = socialPack.preferredNamesByQQ,
      preferenceMemory = prefBody,
      preferenceHeaderOverride = prefBody.map(_ => PreferencePromptFormatter.DefaultHeader),
      netSenseMemory = netSenseBody,
      netSenseHeaderOverride = netSenseBody.map(_ => NetSensePromptFormatter.DefaultHeader),
    )
  }

  private def freshSnapshot(chat: ChatInfo, s: TopicCardSettings): Option[ActiveTopicSnapshot] = {
    val maxAgeMs = math.min(math.max(s.mergeWindowMs, 60_000L), 30 * 60 * 1000L)
    Option(latestTopicByChat.get(chat.serialize)).filter(snap => nowMs() - snap.lastActiveAtMs <= maxAgeMs)
  }

  override def buildJudgeHint(
    chat: ChatInfo,
    event: ChatMessage,
    recentLines: Seq[String],
    currentText: String,
  ): Task[String] = {
    val s = settings
    val snap = freshSnapshot(chat, s)
    val aLine = snap.map { st =>
      val hot =
        if (st.messageCount >= 6) "刚才这个话题正聊得热"
        else if (st.messageCount >= 3) "刚才这个话题还有人在接"
        else "刚才刚起了个话头"
      val joined = if (st.botParticipated) "，你刚才已经接过话" else "，你还没插过话"
      val title = Option(st.title).map(_.trim).filter(_.nonEmpty).getOrElse("这个话题")
      s"$hot（$title）$joined。"
    }
    val prefQuery =
      (recentLines.takeRight(2) :+ Option(currentText).getOrElse(""))
        .map(_.trim)
        .filter(_.nonEmpty)
        .mkString("\n")
    val prefMatches = preference.matchForText(prefQuery, snap.flatMap(_.embedding), limit = 1)
    val cLine = Option(PreferencePromptFormatter.formatJudgeHint(prefMatches))
      .map(_.trim)
      .filter(_.nonEmpty)
    val interestGateLine: Option[String] = {
      val topStance = prefMatches.headOption.map(_.stance)
      topStance match {
        case Some(PreferenceStance.Bored) =>
          Some("对当前话题无感，没点名或特别合适的话不要硬插。")
        case _ => None
      }
    }
    val bEffect: Task[Option[String]] =
      if (!s.social.enabled || event.senderId <= 0) ZIO.succeed(None)
      else
        socialPool.getProfile(event.senderId).map { opt =>
          opt.map { p =>
            val name =
              SocialNameGuard.sanitizeDisplayName(p.preferredName, p.qqId).getOrElse(s"用户${p.qqId}")
            val safeStance =
              if (SocialKinds.normalizeSource(p.stanceSource) == SocialKinds.SourceMaster) p.stance
              else SocialNameGuard.sanitizeStance(p.stance, p.qqId)
            val tone = SocialPromptFormatter.describeTone(p.familiarity, p.affinity, safeStance)
            s"当前说话的人是$name（$tone）。"
          }
        }
    val stall = Option(TopicStallTracker.shared.judgeHint(chat.serialize))
      .map(_.trim)
      .filter(_.nonEmpty)
    bEffect
      .map { bLine =>
        Seq(aLine, bLine, cLine, interestGateLine, stall)
          .flatten
          .map(_.trim)
          .filter(_.nonEmpty)
          .mkString("\n")
      }
      .orLogDefault(
        "判决提示读取说话人档案失败",
        Seq(aLine, cLine, interestGateLine, stall).flatten.mkString("\n"),
      )
  }

  override def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] = {
    val chat = ChatInfo(event)
    val key = chat.serialize
    val rawCardOrNick =
      event.sender.card.map(_.trim).filter(_.nonEmpty)
        .orElse(event.sender.nickname.map(_.trim).filter(_.nonEmpty))
        .getOrElse("")
    val fallbackWho =
      SocialNameGuard
        .sanitizeDisplayName(rawCardOrNick, event.senderId)
        .getOrElse(s"用户${event.senderId}")
    val whoEffect =
      if (!settings.social.enabled || event.senderId <= 0L) ZIO.succeed(fallbackWho)
      else
        socialPool
          .getProfile(event.senderId)
          .map(
            _.flatMap(p => SocialNameGuard.sanitizeDisplayName(p.preferredName, event.senderId))
              .getOrElse(fallbackWho),
          )
          .orLogDefault("旁听读取说话人首选称呼失败", fallbackWho)
    whoEffect.flatMap { who =>
      val line = IncomingLine(
        messageId = event.messageId,
        senderId = event.senderId,
        senderName = who,
        text = Option(expandedText).getOrElse(""),
        atMs = nowMs(),
      )
      val touch =
        social.touchIncoming(event).catchAll { err =>
          ZIO.logDebug(s"社交触达失败：${err.getMessage}")
        }
      val fast =
        if (!SocialFastDetector.shouldFastLane(line.text)) ZIO.unit
        else
          social
            .observeFastTurn(chat, line)
            .catchAll(err => ZIO.logDebug(s"社交快车道失败：${err.getMessage}"))
            .forkDaemon
            .unit
      val netSenseFast =
        if (!NetSenseFastDetector.shouldFastLane(line.text, settings.netSense.fastReflectSignals))
          ZIO.unit
        else
          netSense
            .observeFastTurn(chat, line)
            .catchAll(err => ZIO.logDebug(s"网感快车道失败：${err.getMessage}"))
            .forkDaemon
            .unit
      val topic =
        buffer
          .offer(key, line, settings, lines => flushBatch(chat, lines).ignore)
          .flatMap { flushed =>
            if (flushed.isEmpty) ZIO.unit
            else flushBatch(chat, flushed).ignore
          }
      touch *> fast *> netSenseFast *> topic
    }
  }

  def observeAfterReply(event: ChatMessage, userText: String, botReply: String): Task[Unit] = {
    val chat = ChatInfo(event)
    val key = chat.serialize
    val reply = Option(botReply).map(_.trim).getOrElse("")
    if (reply.isEmpty) ZIO.unit
    else {
      val line = IncomingLine(
        messageId = event.messageId,
        senderId = event.selfId,
        senderName = "你",
        text = reply,
        atMs = nowMs(),
        isBot = true,
      )
      buffer
        .offer(key, line, settings, lines => flushBatch(chat, lines).ignore)
        .flatMap { flushed =>
          if (flushed.isEmpty) ZIO.unit
          else flushBatch(chat, flushed).ignore
        }
    }
  }

  private[topic_card] def flushBatch(
    chat: ChatInfo,
    lines: List[IncomingLine],
    armTopicSilence: Boolean = true,
  ): Task[Unit] = {
    val usable = lines.filter(l => TopicCardBuffer.isSubstantive(l.text))
    if (usable.isEmpty) ZIO.unit
    else {
      val topicFlush =
        withChatLock(chat.serialize) {
          val s = settings
          val t = nowMs()
          val since = LocalDateTime
            .ofInstant(Instant.ofEpochMilli(t - math.max(0L, s.mergeWindowMs)), ZoneId.systemDefault())
          for {
            open <- pool
              .listRecentForMerge(chat, since, s.maxMergeCandidates)
              .catchAll { err =>
                ZIO.logDebug(s"topic_card 读近期卡片失败：${err.getMessage}").as(Seq.empty)
              }
            actions <- reflectActions(usable, open, t)
            kept = {
              val loveWords =
                if (s.preference.enabled) preference.loveKeywords()
                else Nil
              TopicCardLoveKeep.keepActions(actions, usable, open, loveWords)
            }
            _ <- ZIO.foreachDiscard(kept)(applyAction(chat, usable, open, _, t, armTopicSilence))
          } yield ()
        }
      val socialAsync =
        social
          .observeBatch(chat, usable)
          .catchAll(err => ZIO.logDebug(s"社交慢车道失败：${err.getMessage}"))
          .forkDaemon
          .unit
      val prefAsync =
        preference
          .observeBatch(usable)
          .catchAll(err => ZIO.logDebug(s"喜好慢车道失败：${err.getMessage}"))
          .forkDaemon
          .unit
      topicFlush *> socialAsync *> prefAsync
    }
  }

  /**
   * 开口前先冲刷本会话缓冲；后台独立运行写库，只对当前等待加超时，
   * 避免超时中断把已经 drain 出来的消息直接丢掉。
   */
  private[topic_card] def drainAndFlush(chat: ChatInfo, timeoutMs: Long): Task[Unit] =
    buffer.drain(chat.serialize).flatMap { lines =>
      if (lines.isEmpty) ZIO.unit
      else
        for {
          fiber <- flushBatch(chat, lines, armTopicSilence = false)
            .catchAll(err => ZIO.logDebug(s"topic_card 开口前冲刷失败：${err.getMessage}"))
            .forkDaemon
          _ <- fiber.await.timeout(Duration.fromMillis(math.max(0L, timeoutMs))).unit
        } yield ()
    }

  protected def loadSemanticOrLatest(
    chat: ChatInfo,
    recentLines: Seq[String],
    currentText: String,
    now: LocalDateTime,
    s: TopicCardSettings,
  ): Task[MemoryPromptBits] = {
    val cleanedRecent = recentLines.map(TopicCardBuffer.cleanForMemory).filter(_.nonEmpty).takeRight(3)
    val cleanedCurrent = TopicCardBuffer.cleanForMemory(currentText)
    val queryText = (cleanedRecent :+ cleanedCurrent).filter(_.nonEmpty).mkString("\n").take(800)
    def nearBits(cards: Seq[ChatTopicCardRecord]): Seq[ChatTopicCardRecord] = {
      val clustered = TopicCardRanker.keepFreshestCluster(cards, s.freshestClusterSlackMinutes)
      if (clustered.size < cards.size)
        JamContext.runZIO(
          ZIO.logDebug(
            s"topic_card 近景裁簇：${cards.size}→${clustered.size}（slack=${s.freshestClusterSlackMinutes}m，保留：${clustered.map(_.title).mkString("、")}）",
          ),
        )
      val kept = NearIdleCut.keepCards(clustered, now, s.nearIdleHours)
      if (kept.size < clustered.size)
        JamContext.runZIO(
          ZIO.logDebug(
            s"topic_card 近景闲置硬切：${clustered.size}→${kept.size}（near_idle_hours=${s.nearIdleHours}）",
          ),
        )
      kept
    }

    def bitsFromCards(
      near: Seq[ChatTopicCardRecord],
      deep: Seq[ChatTopicCardRecord] = Nil,
    ): MemoryPromptBits = {
      val nearIds = near.map(_.id).toSet
      val merged = near ++ deep.filterNot(c => nearIds.contains(c.id))
      MemoryPromptBits(
        eventMemory = TopicCardRanker.formatCardsForPrompt(merged, now, s.maxPromptChars),
      )
    }

    val fallbackLatest =
      pool
        .listLatest(chat, s.recallTopK)
        .map(cards => bitsFromCards(nearBits(cards)))
        .catchAll { err =>
          ZIO.logDebug(s"topic_card 取最近卡片失败：${err.getMessage}").as(MemoryPromptBits())
        }

    if (queryText.isEmpty || cfg().embeddingModel.isBlank || cfg().resolvedEmbeddingApiKey.isBlank)
      fallbackLatest
    else {
      embedder
        .embed(queryText)
        .flatMap { emb =>
          if (emb.isEmpty) fallbackLatest
          else {
            val lit = PgVectorLiteral.fromFloats(emb)
            val deepFloor =
              if (s.deepRecallMinScore > 0.0 && s.deepRecallMinScore < 1.0) s.deepRecallMinScore
              else s.minSemanticScore
            val maxDistance = 1.0 - math.min(s.minSemanticScore, deepFloor)
            pool
              .recallByVector(chat, lit, math.max(1, s.recallTopK) * 3, maxDistance)
              .map { hits =>
                val candidates = hits.map { h =>
                  val card = ChatTopicCardRecord(
                    id = h.id,
                    chatType = h.chatType,
                    chatId = h.chatId,
                    title = h.title,
                    summary = h.summary,
                    participants = h.participants,
                    messageCount = h.messageCount,
                    firstMsgId = h.firstMsgId,
                    lastMsgId = h.lastMsgId,
                    startedAt = h.startedAt,
                    lastActiveAt = h.lastActiveAt,
                    updatedAt = h.updatedAt,
                  )
                  val sim = 1.0 - h.distance
                  (card, sim)
                }
                val ranked = TopicCardRanker.rank(candidates, now, s).map(_.card)
                val near = nearBits(ranked)
                val deep =
                  TopicCardDeepRecall.select(candidates, near, s.deepRecallMinScore, s.deepRecallMaxCards)
                bitsFromCards(near, deep)
              }
          }
        }
        .catchAll { err =>
          ZIO.logDebug(s"topic_card 语义召回失败：${err.getMessage}") *> fallbackLatest
        }
    }
  }

  private def withChatLock[A](chatKey: String)(effect: Task[A]): Task[A] =
    ZIO
      .succeed(chatLocks.get(chatKey))
      .flatMap {
        case null =>
          Semaphore.make(1).map { fresh =>
            val prev = chatLocks.putIfAbsent(chatKey, fresh)
            if (prev != null) prev else fresh
          }
        case existing => ZIO.succeed(existing)
      }
      .flatMap(_.withPermit(effect))

}

object TopicCardMemoryEngine {
  lazy val shared: TopicCardMemoryEngine = new TopicCardMemoryEngine()
}
