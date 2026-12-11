package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.database.{ChatTopicCardRecord, MessageRecord, NetSenseTermRecord}
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import o.lartifa.jam.llm.{
  ChatFallbackService,
  ChatFallbackSupport,
  ChatPromptBuilder,
  LLMChatConfig,
  LLMChatSessionGate,
  OpenAiChatClient,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, NetSensePool}
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}

/**
 * D 区网感编排：规则/信号快车道、近景命中、夜间读对话原文低可信度提炼。
 */
class NetSenseMemoryService(
  pool: NetSensePool = NetSensePool.shared,
  topicPool: ChatTopicCardPool = ChatTopicCardPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
  recentMessages: (ChatInfo, Int) => Task[Seq[MessageRecord]] =
    (chat, limit) => JamContext.messagePool.lastsForChat(chat, limit, 1),
  activeChats: () => List[ChatInfo] =
    () => LLMChatSessionGate.snapshot.flatMap(ChatInfo.parseKey),
  preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] =
    ids => ChatFallbackService.preferredNamesByQQ(ids),
  lookupMessageById: Long => Task[Option[MessageRecord]] =
    ChatFallbackSupport.defaultLookupMessage,
  characterName: () => String = () => scala.util.Try(JamConfig.config.name).getOrElse(""),
) {
  private def settings: NetSenseSettings = cfg().topicCard.netSense

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  def observeFastTurn(chat: ChatInfo, line: IncomingLine): Task[Unit] = {
    val s = settings
    if (!s.enabled) ZIO.unit
    else
      NetSenseFastDetector.extract(line.text) match {
        case Some(draft0) =>
          val draft = draft0.copy(confidence = s.taughtConfidence)
          pool
            .upsert(chat, draft, now)
            .catchAll { err =>
              ZIO.logDebug(s"网感快车道失败：${err.getMessage}")
            }
        case None =>
          if (
            !s.fastReflectEnabled ||
            !NetSenseFastDetector.shouldReflectFastLane(line.text, s.fastReflectSignals) ||
            cfg().resolvedReflectApiKey.isBlank
          ) ZIO.unit
          else reflectFastTurn(chat, line, s)
      }
  }

  private def reflectFastTurn(
    chat: ChatInfo,
    line: IncomingLine,
    s: NetSenseSettings,
  ): Task[Unit] = {
    val fetchCount = math.max(4, s.fastNeighborLimit * 4)
    val cutoff =
      LocalDateTime.ofInstant(
        Instant.ofEpochMilli(line.atMs - math.max(0L, s.fastNeighborWindowMs)),
        ZoneId.systemDefault(),
      )
    val trimmedCurrent = Option(line.text).map(_.trim).getOrElse("")
    for {
      recent <- recentMessages(chat, fetchCount).orLogDefault("网感快车道读取近期消息失败", Nil)
      neighbors =
        if (s.fastNeighborLimit <= 0) Nil
        else
          ChatPromptBuilder
            .forPrompt(recent)
            .filter { r =>
              r.senderId == line.senderId &&
              (line.messageId <= 0 || r.messageId != line.messageId) &&
              !r.timestamp.isBefore(cutoff) &&
              Option(r.message).map(_.trim).exists(t => t.nonEmpty && t != trimmedCurrent)
            }
            .reverse
            .takeRight(s.fastNeighborLimit)
            .map(r => Option(r.message).getOrElse("").trim)
            .toList
      prompt = NetSenseNightlyExtractor.buildFastPrompt(line.senderName, neighbors, trimmedCurrent)
      raw <- chatClient
        .complete(prompt.system, prompt.user, reflect = true, webSearch = false)
        .catchAll { err =>
          ZIO.logDebug(s"网感长段快车道模型失败：${err.getMessage}").as("")
        }
      drafts =
        NetSenseNightlyExtractor
          .parseDraftsStrict(raw, s.taughtConfidence, source = NetSenseSources.TaughtByUser)
          .getOrElse(Nil)
      _ <- ZIO.foreachDiscard(drafts) { d =>
        pool.upsert(chat, d.copy(confidence = s.taughtConfidence), now).ignore
      }
      _ <-
        if (drafts.isEmpty) ZIO.unit
        else ZIO.logDebug(s"网感长段快车道入库 ${chat.serialize}：${drafts.size} 条")
    } yield ()
  }

  def buildPromptBits(
    chat: ChatInfo,
    recentLines: Seq[String],
    currentText: String,
  ): Task[Option[String]] = {
    if (!settings.enabled) ZIO.succeed(None)
    else {
      val texts =
        (recentLines.takeRight(4) :+ Option(currentText).getOrElse(""))
          .map(_.trim)
          .filter(_.nonEmpty)
      if (texts.isEmpty) ZIO.succeed(None)
      else
        pool
          .matchHints(chat, texts, settings.maxPromptTerms, now)
          .flatMap { hits =>
            val body = NetSensePromptFormatter.formatForPrompt(hits, settings.maxPromptChars)
            if (body.isEmpty) ZIO.succeed(None)
            else
              ZIO
                .foreachDiscard(hits)(h => pool.bumpHit(h.id, now).ignore)
                .as(Some(body))
          }
          .catchAll { err =>
            ZIO.logDebug(s"网感近景命中失败：${err.getMessage}").as(None)
          }
    }
  }

  def runNightlyMaintenance(): Task[Unit] =
    runScopedMaintenance(label = "夜间", windowHours = None, callKind = "")

  /** 中午近窗：只扫活跃会话、固定短窗，LLM 带 kind=noon。 */
  def runNoonMaintenance(windowHours: Int): Task[Unit] =
    runScopedMaintenance(
      label = "中午",
      windowHours = Some(math.max(1, windowHours)),
      callKind = "noon",
    )

  private def runScopedMaintenance(
    label: String,
    windowHours: Option[Int],
    callKind: String,
  ): Task[Unit] = {
    val s = settings
    if (!s.enabled) ZIO.unit
    else {
      val chats = activeChats()
      val prune =
        pool
          .pruneStaleAndExpired(s.staleIdleDays, s.staleMaxConfidence, now)
          .flatMap { case (expired, stale) =>
            if (expired == 0 && stale == 0) ZIO.unit
            else ZIO.logDebug(s"网感${label}清理：到期抑制 $expired 条，冷门过期 $stale 条")
          }
          .catchAll { err =>
            ZIO.logDebug(s"网感${label}清理失败：${err.getMessage}")
          }
      val maintain =
        if (chats.isEmpty) ZIO.logDebug(s"网感${label}：无开闲聊会话")
        else
          ZIO.foreachDiscard(chats) { chat =>
            maintainChat(chat, label, windowHours, callKind).catchAllCause { cause =>
              val msg =
                cause.failureOption
                  .orElse(cause.dieOption.collect { case t: Throwable => t })
                  .map(_.getMessage)
                  .getOrElse(cause.prettyPrint.take(200))
              ZIO.logDebug(s"网感${label}整理失败 ${chat.serialize}：$msg")
            }
          }
      prune *> maintain
    }
  }

  private def maintainChat(
    chat: ChatInfo,
    label: String,
    windowHours: Option[Int],
    callKind: String,
  ): Task[Unit] = {
    val s = settings
    for {
      cards0 <- topicPool.listLatest(chat, s.nightlyCardLimit).orLogDefault(s"网感${label}读取话题卡失败", Nil)
      rawMsgs <- recentMessages(chat, math.max(20, s.nightlyMessageLimit))
        .orLogDefault(s"网感${label}读取近期消息失败", Nil)
      windowStart = windowHours match {
        case Some(h) => now.minusHours(h.toLong)
        case None if cards0.nonEmpty => cards0.iterator.map(_.startedAt).min.minusMinutes(5)
        case None => now.minusHours(24)
      }
      cards =
        if (windowHours.isEmpty) cards0
        else cards0.filter(c => !c.lastActiveAt.isBefore(windowStart))
      windowMsgs =
        ChatPromptBuilder
          .forPrompt(rawMsgs)
          .reverseIterator
          .filter(r => !r.timestamp.isBefore(windowStart) && Option(r.message).exists(_.trim.nonEmpty))
          .toList
      drafts <-
        if (windowMsgs.isEmpty && cards.isEmpty) ZIO.succeed(Nil: List[NetSenseDraft])
        else if (cfg().resolvedReflectApiKey.isBlank)
          ZIO.succeed(ruleFallback(windowMsgs, cards, s))
        else if (windowMsgs.nonEmpty)
          extractFromConversation(windowMsgs, cards, s, callKind)
        else
          extractWithModel(cards, s, callKind)
      _ <- ZIO.foreachDiscard(drafts) { d =>
        pool.upsert(chat, d.copy(confidence = s.nightlyConfidence), now).ignore
      }
      _ <-
        if (drafts.isEmpty) ZIO.unit
        else ZIO.logDebug(s"网感${label}入库 ${chat.serialize}：${drafts.size} 条")
    } yield ()
  }

  private def ruleFallback(
    windowMsgs: List[MessageRecord],
    cards: Seq[ChatTopicCardRecord],
    s: NetSenseSettings,
  ): List[NetSenseDraft] = {
    val fromMsgs = NetSenseNightlyExtractor.extractRulesFromMessages(windowMsgs)
    val fromCards = NetSenseNightlyExtractor.extractRules(cards, s.nightlyMinRepeat)
    (fromMsgs ++ fromCards)
      .groupBy(_.term.trim.toLowerCase)
      .values
      .iterator
      .map(_.head.copy(confidence = s.nightlyConfidence))
      .take(8)
      .toList
  }

  private def extractFromConversation(
    windowMsgs: List[MessageRecord],
    cards: Seq[ChatTopicCardRecord],
    s: NetSenseSettings,
    callKind: String,
  ): Task[List[NetSenseDraft]] = {
    val sliced = windowMsgs.takeRight(80)
    if (sliced.isEmpty) ZIO.succeed(Nil)
    else {
      val effectiveSelfId = sliced.iterator.map(_.selfId).find(_ > 0L).getOrElse(0L)
      ChatFallbackSupport
        .expandHistoryWithPreferred(
          records = sliced,
          selfId = effectiveSelfId,
          characterName = characterName(),
          preferredNamesLookup = preferredNamesLookup,
          lookupMessageById = lookupMessageById,
        )
        .flatMap { case (expanded, preferred, _, _) =>
          val dialogueLines = formatDialogueWindow(
            expanded.toList,
            maxTotalChars = 3600,
            effectiveSelfId = effectiveSelfId,
            preferred = preferred,
          )
          if (dialogueLines.isEmpty) ZIO.succeed(Nil)
          else {
            val prompt = NetSenseNightlyExtractor.buildConversationPrompt(dialogueLines, cards)
            val maxTok = if (callKind == "noon") Some(1024) else None
            val call =
              if (callKind.nonEmpty)
                chatClient.completeAs(
                  callKind,
                  prompt.system,
                  prompt.user,
                  maxTokensOverride = maxTok,
                  reflect = true,
                  webSearch = false,
                )
              else
                chatClient.complete(
                  prompt.system,
                  prompt.user,
                  maxTokensOverride = maxTok,
                  reflect = true,
                  webSearch = false,
                )
            call
              .map { raw =>
                NetSenseNightlyExtractor
                  .parseDraftsStrict(raw, s.nightlyConfidence)
                  .getOrElse(ruleFallback(windowMsgs, cards, s))
              }
              .catchAllCause { cause =>
                val msg =
                  cause.failureOption
                    .orElse(cause.dieOption.collect { case t: Throwable => t })
                    .map(_.getMessage)
                    .getOrElse(cause.prettyPrint.take(200))
                ZIO
                  .logDebug(s"网感原文提炼失败，改用规则：$msg")
                  .as(ruleFallback(windowMsgs, cards, s))
              }
          }
        }
    }
  }

  private def formatDialogueWindow(
    msgs: List[MessageRecord],
    maxTotalChars: Int,
    effectiveSelfId: Long,
    preferred: Map[Long, String],
  ): List[String] = {
    val lines = msgs.map { r =>
      val hhmm = r.timestamp.toLocalTime.toString.take(5)
      val rowSelfId = if (r.selfId > 0L) r.selfId else effectiveSelfId
      val body = ChatPromptBuilder.formatRecord(r, rowSelfId, redactImages = true, preferredNamesByQQ = preferred)
      s"$hhmm $body"
    }
    var used = 0
    val kept = scala.collection.mutable.ListBuffer.empty[String]
    lines.reverseIterator.foreach { line =>
      if (used + line.length + 1 <= maxTotalChars || kept.isEmpty) {
        kept.prepend(line.take(maxTotalChars))
        used += line.length + 1
      }
    }
    kept.toList
  }

  private def extractWithModel(
    cards: Seq[ChatTopicCardRecord],
    s: NetSenseSettings,
    callKind: String,
  ): Task[List[NetSenseDraft]] = {
    val prompt = NetSenseNightlyExtractor.buildPrompt(cards)
    val maxTok = if (callKind == "noon") Some(1024) else None
    val call =
      if (callKind.nonEmpty)
        chatClient.completeAs(
          callKind,
          prompt.system,
          prompt.user,
          maxTokensOverride = maxTok,
          reflect = true,
          webSearch = false,
        )
      else
        chatClient.complete(
          prompt.system,
          prompt.user,
          maxTokensOverride = maxTok,
          reflect = true,
          webSearch = false,
        )
    call
      .map { raw =>
        NetSenseNightlyExtractor
          .parseDraftsStrict(raw, s.nightlyConfidence)
          .getOrElse(
            NetSenseNightlyExtractor
              .extractRules(cards, s.nightlyMinRepeat)
              .map(_.copy(confidence = s.nightlyConfidence)),
          )
      }
      .catchAllCause { cause =>
        val msg =
          cause.failureOption
            .orElse(cause.dieOption.collect { case t: Throwable => t })
            .map(_.getMessage)
            .getOrElse(cause.prettyPrint.take(200))
        ZIO
          .logDebug(s"网感模型提炼失败，改用规则：$msg")
          .as(
            NetSenseNightlyExtractor
              .extractRules(cards, s.nightlyMinRepeat)
              .map(_.copy(confidence = s.nightlyConfidence)),
          )
      }
  }

  def listForMaster(chat: ChatInfo): Task[String] =
    pool.listScopedOnly(chat, now = now).map(NetSensePromptFormatter.formatList)

  def rememberManual(chat: ChatInfo, term: String, meaning: String): Task[Unit] =
    pool.upsert(
      chat,
      NetSenseDraft(
        term = term,
        meaning = meaning,
        source = NetSenseSources.Manual,
        confidence = settings.manualConfidence,
      ),
      now,
    )

  def revise(
    chat: ChatInfo,
    term: String,
    meaning: String,
    confidence: Option[Int],
  ): Task[Boolean] =
    pool.updateMeaning(chat, term, meaning, confidence, now)

  def forget(chat: ChatInfo, term: String): Task[Boolean] =
    pool.deleteByTerm(chat, term, settings.suppressTtlDays, now)

  def find(chat: ChatInfo, term: String): Task[Option[NetSenseTermRecord]] =
    pool.findByTerm(chat, term)
}

object NetSenseMemoryService {
  val shared: NetSenseMemoryService = new NetSenseMemoryService()
}
