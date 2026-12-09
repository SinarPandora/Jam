package o.lartifa.jam.llm.memory.topic_card

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.gate.{TopicShiftSilence, TopicShiftSilenceLogic}
import o.lartifa.jam.llm.memory.net_sense.{NetSenseFastDetector, NetSenseMemoryService, NetSensePromptFormatter}
import o.lartifa.jam.llm.memory.preference.{PreferenceMemoryService, PreferencePromptFormatter, PreferenceStance}
import o.lartifa.jam.llm.memory.social.{
  SocialFastDetector,
  SocialMemoryService,
  SocialPromptFormatter,
  SocialSeatPrompt,
}
import o.lartifa.jam.llm.memory.{MemoryEngine, MemoryPromptBits}
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient, OpenAiEmbeddingClient, PgVectorLiteral}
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
  pool: ChatTopicCardPool = ChatTopicCardPool.shared,
  embedder: OpenAiEmbeddingClient = OpenAiEmbeddingClient.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  buffer: TopicCardBuffer = TopicCardBuffer.shared,
  social: SocialMemoryService = SocialMemoryService.shared,
  preference: PreferenceMemoryService = PreferenceMemoryService.shared,
  netSense: NetSenseMemoryService = NetSenseMemoryService.shared,
  socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
  topicShiftSilence: TopicShiftSilence = TopicShiftSilence.shared,
) extends MemoryEngine {

  private val chatLocks: ConcurrentHashMap[String, Semaphore] = new ConcurrentHashMap()
  private val latestTopicByChat: ConcurrentHashMap[String, ActiveTopicSnapshot] = new ConcurrentHashMap()

  private def logDebug(msg: String): Unit =
    Option(JamContext.loggerFactory.get())
      .map(_.getLogger(classOf[TopicCardMemoryEngine]))
      .foreach(_.debug(msg))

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
              ZIO.succeed(logDebug(s"topic_card 时间段回顾失败：${err.getMessage}")).as(MemoryPromptBits())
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
      _ <- drainAndFlush(chat, s.drainTimeoutMs).catchAll(_ => ZIO.unit)
      packed <- topicEffect.zipPar(socialEffect.zipPar(prefEffect.zipPar(netSenseEffect)))
      (topicBits, (socialPack, (prefBody, netSenseBody))) = packed
    } yield topicBits.copy(
      socialMemory = socialPack.body,
      socialHeaderOverride = socialPack.body.map(_ => SocialPromptFormatter.DefaultHeader),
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
      val lowHeatUnjoined = snap.forall(st => st.messageCount < 3 && !st.botParticipated)
      topStance match {
        case Some(PreferenceStance.Bored) =>
          Some("对当前话题无感，没点名或特别合适的话不要硬插。")
        case None if s.preference.enabled && lowHeatUnjoined =>
          Some("当前话题不在你偏好的范围里，热度也还没起来，没叫到你优先不回。")
        case None if s.preference.enabled && snap.exists(_.messageCount < 6) =>
          Some("当前话题没命中你的偏好，不是特别好接就别硬凑。")
        case None if !s.preference.enabled && snap.isDefined && lowHeatUnjoined =>
          Some("刚才刚起话头且你还没插过话，没叫到你优先不回。")
        case _ => None
      }
    }
    val bEffect: Task[Option[String]] =
      if (!s.social.enabled || event.senderId <= 0) ZIO.succeed(None)
      else
        socialPool.getProfile(event.senderId).map { opt =>
          opt.map { p =>
            val name =
              Option(p.preferredName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${p.qqId}")
            val tone = SocialPromptFormatter.describeTone(p.familiarity, p.affinity, p.stance)
            s"当前说话的人是$name（$tone）。"
          }
        }
    bEffect
      .map { bLine =>
        val stall = Option(o.lartifa.jam.llm.TopicStallTracker.shared.judgeHint(chat.serialize))
          .map(_.trim)
          .filter(_.nonEmpty)
        Seq(aLine, bLine, cLine, interestGateLine, stall)
          .flatten
          .map(_.trim)
          .filter(_.nonEmpty)
          .mkString("\n")
      }
      .catchAll { _ =>
        val stall = Option(o.lartifa.jam.llm.TopicStallTracker.shared.judgeHint(chat.serialize))
          .map(_.trim)
          .filter(_.nonEmpty)
        ZIO.succeed(Seq(aLine, cLine, interestGateLine, stall).flatten.mkString("\n"))
      }
  }

  override def observeIncoming(event: ChatMessage, expandedText: String): Task[Unit] = {
    val chat = ChatInfo(event)
    val key = chat.serialize
    val who =
      event.sender.card.map(_.trim).filter(_.nonEmpty)
        .orElse(event.sender.nickname.map(_.trim).filter(_.nonEmpty))
        .getOrElse(s"用户${event.senderId}")
    val line = IncomingLine(
      messageId = event.messageId,
      senderId = event.senderId,
      senderName = who,
      text = Option(expandedText).getOrElse(""),
      atMs = nowMs(),
    )
    val touch =
      social.touchIncoming(event).catchAll { err =>
        ZIO.succeed(logDebug(s"社交触达失败：${err.getMessage}"))
      }
    val fast =
      if (!SocialFastDetector.shouldFastLane(line.text)) ZIO.unit
      else
        social
          .observeFastTurn(chat, line)
          .catchAll(err => ZIO.succeed(logDebug(s"社交快车道失败：${err.getMessage}")))
          .forkDaemon
          .unit
    val netSenseFast =
      if (!NetSenseFastDetector.shouldFastLane(line.text, settings.netSense.fastReflectSignals))
        ZIO.unit
      else
        netSense
          .observeFastTurn(chat, line)
          .catchAll(err => ZIO.succeed(logDebug(s"网感快车道失败：${err.getMessage}")))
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
                ZIO.succeed(logDebug(s"topic_card 读近期卡片失败：${err.getMessage}")).as(Seq.empty)
              }
            actions <- reflectActions(usable, open, t)
            _ <- ZIO.foreachDiscard(actions)(applyAction(chat, usable, open, _, t, armTopicSilence))
          } yield ()
        }
      val socialAsync =
        social
          .observeBatch(chat, usable)
          .catchAll(err => ZIO.succeed(logDebug(s"社交慢车道失败：${err.getMessage}")))
          .forkDaemon
          .unit
      val prefAsync =
        preference
          .observeBatch(usable)
          .catchAll(err => ZIO.succeed(logDebug(s"喜好慢车道失败：${err.getMessage}")))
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
            .catchAll(err => ZIO.succeed(logDebug(s"topic_card 开口前冲刷失败：${err.getMessage}")))
            .forkDaemon
          _ <- fiber.await.timeout(Duration.fromMillis(math.max(0L, timeoutMs))).unit
        } yield ()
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

  private def reflectActions(
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    t: Long,
  ): Task[List[TopicCardAction]] = {
    val c = cfg()
    if (c.resolvedReflectApiKey.isBlank) {
      ZIO.succeed(TopicCardReflector.fallbackAction(batch, open, t).toList)
    } else {
      val prompt = TopicCardReflector.buildPrompt(batch, open)
      chatClient
        .complete(prompt.system, prompt.user, reflect = true)
        .map { raw =>
          TopicCardReflector.parseActionsStrict(raw, open.map(_.id).toSet) match {
            case Some(actions) => actions
            case None          => TopicCardReflector.fallbackAction(batch, open, t).toList
          }
        }
        .catchAll { err =>
          ZIO
            .succeed(logDebug(s"topic_card reflect 失败，降级：${err.getMessage}"))
            .as(TopicCardReflector.fallbackAction(batch, open, t).toList)
        }
    }
  }

  private def applyAction(
    chat: ChatInfo,
    batch: List[IncomingLine],
    open: Seq[ChatTopicCardRecord],
    action: TopicCardAction,
    t: Long,
    armTopicSilence: Boolean,
  ): Task[Unit] = {
    val now = LocalDateTime.ofInstant(Instant.ofEpochMilli(t), ZoneId.systemDefault())
    val firstMsg = batch.map(_.messageId).filter(_ > 0).minOption.getOrElse(0L)
    val lastMsg = batch.map(_.messageId).filter(_ > 0).maxOption.getOrElse(0L)
    action match {
      case TopicCardAction.CreateCard(title, summary, participants, messageCount) =>
        val botInvolved = batch.exists(_.isBot)
        for {
          embPair <- embedTextWithVector(s"$title\n$summary")
          (embLit, embVec) = embPair
          _ <- pool
            .insertCard(
              chat = chat,
              title = title,
              summary = summary,
              participants = participants.mkString("、"),
              messageCount = messageCount,
              firstMsgId = firstMsg,
              lastMsgId = lastMsg,
              embeddingLiteral = embLit,
              startedAt = now,
              lastActiveAt = now,
            )
            .unit
          _ <- ZIO.succeed {
            latestTopicByChat.put(
              chat.serialize,
              ActiveTopicSnapshot(
                title = title,
                participants = participants.mkString("、"),
                messageCount = messageCount,
                lastActiveAtMs = t,
                embedding = embVec,
                botParticipated = botInvolved,
              ),
            )
          }
          _ <-
            if (
              armTopicSilence &&
              !botInvolved &&
              chat.chatType == MessageType.GROUP &&
              TopicShiftSilenceLogic.isEnabled(cfg().replyGate)
            ) topicShiftSilence.arm(chat.serialize, title, t)
            else ZIO.unit
        } yield ()
      case TopicCardAction.UpdateCard(id, title, summary, participants, messageCountDelta) =>
        val old = open.find(_.id == id)
        val mergedPeople =
          (old.map(o => splitPeople(o.participants)).getOrElse(Nil) ++ participants).distinct
        val mc = old.map(_.messageCount).getOrElse(0) + math.max(1, messageCountDelta)
        val prevBot = Option(latestTopicByChat.get(chat.serialize)).exists(_.botParticipated)
        for {
          embPair <- embedTextWithVector(s"$title\n$summary")
          (embLit, embVec) = embPair
          _ <- pool
            .updateCard(
              chat = chat,
              id = id,
              title = title,
              summary = summary,
              participants = mergedPeople.mkString("、"),
              messageCount = mc,
              lastMsgId = if (lastMsg > 0) lastMsg else old.map(_.lastMsgId).getOrElse(0L),
              embeddingLiteral = embLit,
              lastActiveAt = now,
            )
            .unit
          _ <- ZIO.succeed {
            latestTopicByChat.put(
              chat.serialize,
              ActiveTopicSnapshot(
                title = title,
                participants = mergedPeople.mkString("、"),
                messageCount = mc,
                lastActiveAtMs = t,
                embedding = embVec,
                botParticipated = prevBot || batch.exists(_.isBot),
              ),
            )
          }
        } yield ()
    }
  }

  private def loadSemanticOrLatest(
    chat: ChatInfo,
    recentLines: Seq[String],
    currentText: String,
    now: LocalDateTime,
    s: TopicCardSettings,
  ): Task[MemoryPromptBits] = {
    val cleanedRecent = recentLines.map(TopicCardBuffer.cleanForMemory).filter(_.nonEmpty).takeRight(3)
    val cleanedCurrent = TopicCardBuffer.cleanForMemory(currentText)
    val queryText = (cleanedRecent :+ cleanedCurrent).filter(_.nonEmpty).mkString("\n").take(800)
    def bitsFromCards(cards: Seq[ChatTopicCardRecord]): MemoryPromptBits = {
      val clustered = TopicCardRanker.keepFreshestCluster(cards, s.freshestClusterSlackMinutes)
      if (clustered.size < cards.size)
        logDebug(
          s"topic_card 近景裁簇：${cards.size}→${clustered.size}（slack=${s.freshestClusterSlackMinutes}m，保留：${clustered.map(_.title).mkString("、")}）",
        )
      val kept = NearIdleCut.keepCards(clustered, now, s.nearIdleHours)
      if (kept.size < clustered.size)
        logDebug(
          s"topic_card 近景闲置硬切：${clustered.size}→${kept.size}（near_idle_hours=${s.nearIdleHours}）",
        )
      MemoryPromptBits(
        eventMemory = TopicCardRanker.formatCardsForPrompt(kept, now, s.maxPromptChars),
      )
    }

    val fallbackLatest =
      pool
        .listLatest(chat, s.recallTopK)
        .map(bitsFromCards)
        .catchAll { err =>
          ZIO.succeed(logDebug(s"topic_card 取最近卡片失败：${err.getMessage}")).as(MemoryPromptBits())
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
            val maxDistance = 1.0 - s.minSemanticScore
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
                bitsFromCards(ranked)
              }
          }
        }
        .catchAll { err =>
          ZIO.succeed(logDebug(s"topic_card 语义召回失败：${err.getMessage}")) *> fallbackLatest
        }
    }
  }

  private def embedText(text: String): Task[Option[String]] =
    embedTextWithVector(text).map(_._1)

  private def embedTextWithVector(text: String): Task[(Option[String], Option[Array[Float]])] = {
    val c = cfg()
    if (c.embeddingModel.isBlank || c.resolvedEmbeddingApiKey.isBlank)
      ZIO.succeed((None, None))
    else
      embedder
        .embed(text.take(800))
        .map { arr =>
          if (arr.isEmpty) (None, None)
          else (Some(PgVectorLiteral.fromFloats(arr)), Some(arr))
        }
        .catchAll { err =>
          ZIO.succeed(logDebug(s"topic_card 嵌入失败：${err.getMessage}")).as((None, None))
        }
  }

  private def splitPeople(raw: String): List[String] =
    Option(raw).getOrElse("").split("[,，、]").iterator.map(_.trim).filter(_.nonEmpty).toList
}

/** A 区最近活跃话题内存快照：供裁判软信号与 C 区零 API 向量匹配。 */
final case class ActiveTopicSnapshot(
  title: String,
  participants: String,
  messageCount: Int,
  lastActiveAtMs: Long,
  embedding: Option[Array[Float]],
  botParticipated: Boolean = false,
)

object TopicCardMemoryEngine {
  lazy val shared: TopicCardMemoryEngine = new TopicCardMemoryEngine()
}
