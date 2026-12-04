package o.lartifa.jam.llm.memory.net_sense

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.database.NetSenseTermRecord
import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import o.lartifa.jam.llm.{LlmChatConfig, LlmChatSessionGate, OpenAiChatClient}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.pool.{ChatTopicCardPool, JamContext, NetSensePool}
import _root_.zio.{Task, ZIO}

import java.time.{Instant, LocalDateTime, ZoneId}

/**
 * D 区网感编排：规则快车道、近景命中、夜间低可信度提炼。
 */
class NetSenseMemoryService(
  pool: NetSensePool = NetSensePool.shared,
  topicPool: ChatTopicCardPool = ChatTopicCardPool.shared,
  chatClient: OpenAiChatClient = OpenAiChatClient.shared,
  cfg: () => LlmChatConfig = () => LlmChatConfig.config,
  nowMs: () => Long = () => System.currentTimeMillis(),
) {
  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(classOf[NetSenseMemoryService])

  private def settings: NetSenseSettings = cfg().topicCard.netSense

  private def now: LocalDateTime =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs()), ZoneId.systemDefault())

  def observeFastTurn(chat: ChatInfo, line: IncomingLine): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else
      NetSenseFastDetector.extract(line.text) match {
        case None => ZIO.unit
        case Some(draft0) =>
          val draft = draft0.copy(confidence = settings.taughtConfidence)
          pool
            .upsert(chat, draft, now)
            .catchAll { err =>
              ZIO.succeed(logger.debug(s"网感快车道失败：${err.getMessage}"))
            }
      }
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
            ZIO.succeed(logger.debug(s"网感近景命中失败：${err.getMessage}")).as(None)
          }
    }
  }

  def runNightlyMaintenance(): Task[Unit] = {
    if (!settings.enabled) ZIO.unit
    else {
      val chats = LlmChatSessionGate.snapshot.flatMap(ChatInfo.parseKey)
      if (chats.isEmpty)
        ZIO.succeed(logger.debug("网感夜间：无开闲聊会话"))
      else
        ZIO
          .foreachDiscard(chats) { chat =>
            maintainChat(chat).catchAll { err =>
              ZIO.succeed(logger.debug(s"网感夜间整理失败 ${chat.serialize}：${err.getMessage}"))
            }
          }
    }
  }

  private def maintainChat(chat: ChatInfo): Task[Unit] = {
    val s = settings
    for {
      cards <- topicPool.listLatest(chat, s.nightlyCardLimit).catchAll(_ => ZIO.succeed(Nil))
      drafts <-
        if (cards.isEmpty) ZIO.succeed(Nil: List[NetSenseDraft])
        else if (cfg().resolvedReflectApiKey.isBlank)
          ZIO.succeed(
            NetSenseNightlyExtractor
              .extractRules(cards, s.nightlyMinRepeat)
              .map(_.copy(confidence = s.nightlyConfidence)),
          )
        else extractWithModel(cards, s)
      _ <- ZIO.foreachDiscard(drafts) { d =>
        pool.upsert(chat, d.copy(confidence = s.nightlyConfidence), now).ignore
      }
      _ <-
        if (drafts.isEmpty) ZIO.unit
        else ZIO.succeed(logger.debug(s"网感夜间入库 ${chat.serialize}：${drafts.size} 条"))
    } yield ()
  }

  private def extractWithModel(
    cards: Seq[o.lartifa.jam.database.ChatTopicCardRecord],
    s: NetSenseSettings,
  ): Task[List[NetSenseDraft]] = {
    val prompt = NetSenseNightlyExtractor.buildPrompt(cards)
    chatClient
      .complete(prompt.system, prompt.user, reflect = true, webSearch = false)
      .map { raw =>
        val parsed = NetSenseNightlyExtractor.parseDrafts(raw, s.nightlyConfidence)
        if (parsed.nonEmpty) parsed
        else
          NetSenseNightlyExtractor
            .extractRules(cards, s.nightlyMinRepeat)
            .map(_.copy(confidence = s.nightlyConfidence))
      }
      .catchAll { err =>
        ZIO
          .succeed(logger.debug(s"网感夜间模型提炼失败，改用规则：${err.getMessage}"))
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
