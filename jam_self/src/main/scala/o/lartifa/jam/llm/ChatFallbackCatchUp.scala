package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.gate.BusyHoursGate
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, SenderInfo}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.pool.JamContext
import zio.{Duration, Task, ZIO}

import java.time.ZoneId

/**
 * 离开结束回到看群：用未读做一次回复检测，该回就带上未读回。
 */
private[llm] trait ChatFallbackCatchUp { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery
      with ChatFallbackCatchUp =>

  protected def catchUpAway: CatchUpAwayTracker
  protected def catchUpContextOverride: java.util.concurrent.ConcurrentHashMap[String, Integer]

  def pollCatchUp(nowMs: Long = System.currentTimeMillis()): Task[Unit] =
    pollCatchUpChats(allowedGroupChats(), nowMs)

  private[llm] def pollCatchUpChats(chats: List[ChatInfo], nowMs: Long): Task[Unit] = {
    val c = cfg()
    if (!c.enabled || c.apiKey.isBlank) ZIO.unit
    else if (catchUpAway.isSleeping) ZIO.unit
    else
      ZIO.foreachDiscard(chats) { chat =>
        pollOneChat(chat, c, nowMs).catchAll { err =>
          ZIO.logDebug(s"补看扫描失败 ${chat.serialize}：${err.getMessage}")
        }
      }
  }

  def catchUpAfterWake(nowMs: Long = System.currentTimeMillis()): Task[Unit] =
    catchUpAfterWakeChats(allowedGroupChats(), nowMs)

  private[llm] def catchUpAfterWakeChats(chats: List[ChatInfo], nowMs: Long): Task[Unit] = {
    val awayMs = catchUpAway.sleepAwayMs(nowMs)
    val sleepStart = nowMs - awayMs
    catchUpAway.markSleepEnd()
    if (!CatchUpUnreadLogic.longEnough(awayMs)) ZIO.unit
    else
      ZIO.foreachDiscard(chats.zipWithIndex) { case (chat, idx) =>
        ZIO.sleep(Duration.fromMillis(idx.toLong * CatchUpUnreadLogic.GroupStaggerMs)) *>
          catchUpUnread(chat, sleepStart, nowMs).catchAll { err =>
            ZIO.logDebug(s"起床补看失败 ${chat.serialize}：${err.getMessage}")
          }
      }
  }

  def catchUpUnread(
    chat: ChatInfo,
    awayStartedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    triggerOpt: Option[ChatMessage] = None,
  ): Task[Unit] = {
    val c = cfg()
    if (!c.enabled || c.apiKey.isBlank || !sessionAllowed(chat)) ZIO.unit
    else if (chat.chatType != MessageType.GROUP) ZIO.unit
    else {
      val chatKey = chat.serialize
      coordinator.isBusy(chatKey).flatMap {
        case true =>
          ZIO.logInfo(s"离开补看延后（会话正忙）：群=$chatKey")
        case false =>
          loadCatchUpHistory(chat, triggerOpt).flatMap {
            case None =>
              ZIO.logInfo(s"离开补看跳过（无可用群消息）：群=$chatKey")
            case Some((trigger, history)) =>
              runCatchUpJudge(trigger, chat, c, history, awayStartedAtMs, nowMs)
          }
      }
    }
  }

  private def pollOneChat(chat: ChatInfo, c: LLMChatConfig, nowMs: Long): Task[Unit] = {
    val gate = c.replyGate
    for {
      mode <- busyHours.loadMode(chat, nowMs)
      awake <- busyHours.isAwake(chat.serialize, gate, nowMs)
      periodLooking = CatchUpUnreadLogic.periodLooking(mode, nowMs)
      wakePaused =
        !periodLooking &&
          BusyHoursGate.isChatActive(mode, awake, nowMs)
      due = catchUpAway.observe(chat.serialize, periodLooking, wakePaused, nowMs)
      _ <- due match {
        case Some(started) => catchUpUnread(chat, started, nowMs)
        case None          => ZIO.unit
      }
    } yield ()
  }

  private def allowedGroupChats(): List[ChatInfo] =
    LLMChatSessionGate.snapshot.flatMap(ChatInfo.parseKey).filter(_.chatType == MessageType.GROUP)

  private def loadCatchUpHistory(
    chat: ChatInfo,
    triggerOpt: Option[ChatMessage],
  ): Task[Option[(ChatMessage, Seq[MessageRecord])]] =
    triggerOpt match {
      case Some(trigger) =>
        recentHistory(trigger, CatchUpUnreadLogic.FetchLimit)
          .orLogDefault("补看读取近期消息失败", Seq.empty)
          .map(hist => Some((trigger, hist)))
      case None =>
        ZIO
          .attempt(catchUpOutbound())
          .flatMap { out =>
            val probe = probeGroup(chat, out)
            recentHistory(probe, CatchUpUnreadLogic.FetchLimit)
              .orLogDefault("补看读取近期消息失败", Seq.empty)
              .map { hist =>
                hist.find(r => r.messageId > 0L && r.senderId != r.selfId).map { rec =>
                  (recordToGroup(rec, out), hist)
                }
              }
          }
          .orLogDefault("补看还原触发消息失败", None)
    }

  private def formatAwayDuration(ms: Long): String = {
    val totalSec = math.max(0L, ms / 1000L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    if (mins == 0L) s"${secs}秒"
    else if (secs == 0L) s"${mins}分钟"
    else s"${mins}分${secs}秒"
  }

  private def runCatchUpJudge(
    trigger: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    history: Seq[MessageRecord],
    awayStartedAtMs: Long,
    nowMs: Long,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    val awayDesc = formatAwayDuration(nowMs - awayStartedAtMs)
    val unread = history.filter { r =>
      r.messageId > 0L &&
        r.timestamp.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli >= awayStartedAtMs
    }
    val window = history.take(CatchUpUnreadLogic.ContextSize)
    if (unread.isEmpty)
      ZIO.logInfo(s"离开补看结果（无未读消息）：群=$chatKey，离开=$awayDesc")
    else
      buildCatchUpCandidates(trigger, unread, nowMs).flatMap { candidates =>
        val limited = CatchUpUnreadLogic.takeCandidates(candidates)
        if (limited.isEmpty)
          ZIO.logInfo(s"离开补看结果（无候选话题线）：群=$chatKey，离开=$awayDesc，未读=${unread.size}条")
        else
          for {
            _ <- ZIO.logInfo(
              s"开始离开补看：群=$chatKey，离开=$awayDesc，未读=${unread.size}条，候选线=${limited.size}条",
            )
            hint <- asideHint(trigger, chat, c)
            latest = limited.last.summaryLine
            judgments <- replyLinesJudge(
              trigger,
              limited,
              hint,
              Set.empty,
              window,
            )
            approved = ReplyBudgetEnforcer.enforce(
              limited,
              judgments,
              maxDeep = CatchUpUnreadLogic.MaxDeepLines,
              maxLight = CatchUpUnreadLogic.MaxLightLines,
            )
            _ <-
              if (approved.isEmpty)
                ZIO.logInfo(s"离开补看结果（决定不回）：群=$chatKey，离开=$awayDesc，候选线=${limited.size}条")
              else sendCatchUp(trigger, chat, c, approved, latest)
          } yield ()
      }
  }

  private def buildCatchUpCandidates(
    trigger: ChatMessage,
    historyNewestFirst: Seq[MessageRecord],
    nowMs: Long,
  ): Task[List[TopicLineGrouper.CandidateLine]] =
    buildCatchUpLines(trigger, historyNewestFirst, nowMs)

  private def buildCatchUpLines(
    trigger: ChatMessage,
    historyNewestFirst: Seq[MessageRecord],
    nowMs: Long,
  ): Task[List[TopicLineGrouper.CandidateLine]] = {
    val cleanHist = ChatPromptBuilder.forPrompt(historyNewestFirst)
    val chronological = cleanHist.reverse
    preferredNamesLookup(
      trigger.senderId :: chronological.iterator.map(_.senderId).toList,
    ).flatMap { preferred =>
      val nameOf =
        ChatFallbackService.senderNameResolver(cleanHist, trigger.selfId, characterName(), preferred)
      expandHistoryRecords(chronological, historyNewestFirst, nameOf, trigger.selfId).map { expanded =>
        val lines = expanded.map { r =>
          val raw = Option(r.rawMessage).filter(_.nonEmpty).getOrElse(Option(r.message).getOrElse(""))
          val tsMs = r.timestamp.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli
          TopicLineGrouper.LineMessage(
            messageId = r.messageId,
            senderId = r.senderId,
            senderName = ChatPromptBuilder.speakerLabel(
              r.senderId,
              trigger.selfId,
              Option(r.senderName).getOrElse(""),
              preferred.getOrElse(r.senderId, ""),
            ),
            rawText = raw,
            expandedText = Option(r.message).getOrElse(""),
            timestampMs = tsMs,
            isBot = trigger.selfId > 0L && r.senderId == trigger.selfId,
          )
        }
        TopicLineGrouper.group(
          historyChronological = lines,
          botSelfId = trigger.selfId,
          characterName = characterName(),
          maxLines = CatchUpUnreadLogic.MaxCandidateLines,
          windowMaxMsgs = CatchUpUnreadLogic.ContextSize,
          windowMaxAgeMs = 0L,
          nowMs = nowMs,
        )
      }
    }
  }

  private def sendCatchUp(
    trigger: ChatMessage,
    chat: ChatInfo,
    c: LLMChatConfig,
    approved: List[ApprovedLine],
    turnText: String,
  ): Task[Unit] = {
    val chatKey = chat.serialize
    coordinator
      .tryBeginNormal(
        chatKey,
        c.replyInterruptMode,
        isDeep = approved.exists(_.action.isInstanceOf[LineAction.Deep]),
        waitForThink = c.waitForThink,
      )
      .flatMap {
        case None =>
          ZIO.logInfo(s"离开补看结果（跳过，已有回复在生成）：群=$chatKey，放行=${approved.size}条")
        case Some(token) =>
          // fork 只是排队，真正取近窗要等 runMultiLineReply；这里不能马上清掉 60
          catchUpContextOverride.put(chatKey, Int.box(CatchUpUnreadLogic.ContextSize))
          ZIO.logInfo(s"离开补看已进入生成：群=$chatKey，放行=${approved.size}条") *>
            forkMultiLineReply(
              trigger,
              chat,
              c,
              approved,
              turnText,
              excludeIds = Set.empty,
              pace = true,
              token = token,
              deepThink = false,
              isCatchUp = true,
            )
      }
  }

  private def catchUpOutbound(): OutboundGateway =
    Option(JamContext.outbound.get()).getOrElse(SilentOutbound)

  private def probeGroup(chat: ChatInfo, outbound: OutboundGateway): GroupMessage =
    GroupMessage(
      postType = "message",
      messageType = MessageType.GROUP,
      messageId = 0L,
      senderId = 0L,
      selfId = 0L,
      time = 1L,
      message = "",
      rawMessage = "",
      font = 0L,
      subType = None,
      groupId = chat.chatId,
      sender = SenderInfo(0L),
      outbound = outbound,
    )

  private def recordToGroup(rec: MessageRecord, outbound: OutboundGateway): GroupMessage = {
    val timeSec = rec.timestamp.atZone(ZoneId.systemDefault()).toEpochSecond
    GroupMessage(
      postType = Option(rec.postType).filter(_.nonEmpty).getOrElse("message"),
      messageType = MessageType.GROUP,
      messageId = rec.messageId,
      senderId = rec.senderId,
      selfId = rec.selfId,
      time = timeSec,
      message = Option(rec.message).getOrElse(""),
      rawMessage = Option(rec.rawMessage).filter(_.nonEmpty).getOrElse(Option(rec.message).getOrElse("")),
      font = rec.font,
      subType = Option(rec.messageSubType).filter(_.nonEmpty),
      groupId = rec.groupId,
      sender = SenderInfo(rec.senderId, nickname = Option(rec.senderName).filter(_.nonEmpty)),
      outbound = outbound,
    )
  }

  private object SilentOutbound extends OutboundGateway {
    def sendPrivate(userId: Long, message: String, autoEscape: Boolean): Long = -1L
    def sendGroup(groupId: Long, message: String, autoEscape: Boolean): Long = -1L
    def setFriendAddRequest(flag: String, approve: Boolean, remark: String): Unit = ()
    def setGroupAddRequest(
      flag: String,
      requestType: String,
      approve: Boolean,
      reason: String,
    ): Unit = ()
  }
}
