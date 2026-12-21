package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.llm.gate.{NameShutMute, ReplyGate, TopicCardReplyGate, TopicShiftSilence}
import o.lartifa.jam.llm.memory.MemoryEngine
import o.lartifa.jam.llm.memory.topic_card.{NearIdleCut, TopicCardMemoryEngine}
import java.time.LocalDateTime
import o.lartifa.jam.llm.ReplyBudgetEnforcer.{ApprovedLine, LineAction}
import o.lartifa.jam.llm.ReplyJudge.Verdict
import o.lartifa.jam.pool.{
  ExpressionJargonPool,
  JamContext,
  MessagePool,
  PersonaFactsPool,
  SemanticEmojiPool,
  SocialMemoryPool,
}
import zio.{Duration, Task, ZIO}

/**
 * 多线插空 runMultiLineReply。
 */
private[llm] trait ChatFallbackMultiReply { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

  protected def runMultiLineReply(
    event: ChatMessage,
    c: LLMChatConfig,
    approved: List[ApprovedLine],
    turnText: String,
    excludeIds: Set[Long],
    pace: Boolean,
    replyToken: Option[ReplyToken],
    handoff: Option[ReplySendHandoff],
    deepThink: Boolean,
    isCatchUp: Boolean = false,
  ): Task[Unit] = {
    val chat = ChatInfo(event)
    val placeholder = "LLM闲聊兜底"
    val replyScopedVision = ReplyExpand.containsReply(Option(event.message).getOrElse(""))
    for {
      currentText <- expandReplies(event, turnText)
      engine = memoryEngine()
      ctxSize = Option(catchUpContextOverride.remove(chat.serialize)).map(_.intValue).getOrElse(engine.dialogueContextSize)
      history <- recentHistory(event, math.min(200, ctxSize * 3 + 8)).orLogDefault("多线回复读取近期消息失败", Seq.empty)
      dropIds = excludeIds + event.messageId
      cleanHistory = ChatPromptBuilder.forPrompt(history.filterNot(record => dropIds.contains(record.messageId)))
      collapsedHistory = ChatPromptBuilder.collapseConsecutiveBotTurns(cleanHistory, event.selfId)
      histRaw = nearIdleDialogueWindow(collapsedHistory, event.selfId, c).take(ctxSize)
      preferredNames <- ChatFallbackService.preferredNamesByQQ(
        event.senderId :: histRaw.iterator.flatMap { r =>
          r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse(""))
        }.toList,
      )
      nameOf = ChatFallbackService.senderNameResolver(
        cleanHistory,
        event.selfId,
        characterName(),
        preferredNames,
      )
      hist <- expandHistoryRecords(histRaw, history, nameOf, event.selfId)
      visionOn = visionEnabled()
      justSaid =
        if (visionOn) ChatCurrentImages.redactCqImages(currentText)
        else currentText
      recentLines = hist
        .take(3)
        .reverse
        .map(r => ChatPromptBuilder.formatRecord(r, event.selfId, redactImages = true))
      bits <- engine.loadForPrompt(
        chat,
        event,
        recentLines = recentLines,
        currentText = justSaid,
        history = hist,
      )
      note = bits.socialMemory
      expr <- loadExpressionHabits(chat, currentText, c)
      facts <- loadPersonaFacts(
        currentText,
        c,
        recentPlain = hist.take(2).reverse.map(r => Option(r.message).getOrElse("")),
      )
      jargon = ""
      focus <- FocusGroups.siblingContextBlock(chat, c.focusGroups, c.focusContextSize)
      searchOn = LLMWebSearchGate.isEnabled
      visionPreferred = preferredNames ++ bits.preferredNamesByQQ
      dialoguePrep = ChatPromptBuilder.prepareDialogueWithPhotos(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        redactHistoryImages = visionOn,
        annotatePhotoSpeakers = visionOn,
        currentTextOverride = Some(currentText),
        preferredNamesByQQ = visionPreferred,
      )
      approvedPhotoEligibleIds = ChatFallbackService.collectApprovedPhotoIds(approved, hist)
      selectedSlots = ChatFallbackService.selectVisionSlots(
        visionOn = visionOn,
        replyScoped = replyScopedVision,
        currentSenderId = event.senderId,
        currentPlainText = justSaid,
        slots = dialoguePrep.photoSlots,
        historyNewestFirst = hist,
        approvedMessageIds = Some(approvedPhotoEligibleIds),
      )
      images = ChatCurrentImages.extractSlots(
        selectedSlots,
        c.visionMaxBytes,
        c.visionMaxSide,
        c.visionMaxCount,
        c.visionDownloadMaxBytes,
        c.visionMozJpegPath,
      )
      _ <-
        if (dialoguePrep.photoSlots.nonEmpty) {
          val allDesc = dialoguePrep.photoSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
          val pickedDesc =
            if (selectedSlots.isEmpty) "无"
            else selectedSlots.map(s => s"${s.speaker}#${s.index}").mkString("、")
          val sentDesc =
            if (images.isEmpty) "无"
            else images.map(i => s"${i.speaker}#${i.slotIndex}").mkString("、")
          ZIO.logInfo(
            s"看图归属(多线)：触发人=${dialoguePrep.currentSpeaker}，对话图=[$allDesc]，选中=[$pickedDesc]，实际送视觉=[$sentDesc]",
          )
        } else ZIO.unit
      visionAttribution = ChatFallbackService.formatVisionSlotAttribution(
        dialoguePrep.photoSlots,
        images.iterator.map(_.slotIndex).filter(_ > 0).toSet,
      )
      hasVision = images.nonEmpty
      deepCharCap = if (deepThink || hasVision || searchOn) c.maxCharsRich else c.maxChars
      deepCharBudget = bits.recapMaxChars.map(n => math.max(deepCharCap, n)).getOrElse(deepCharCap)
      allowSkip = event.isInstanceOf[GroupMessage]
      skippableLineIds =
        if (allowSkip) approved.filterNot(_.line.mentionsOrQuotesBot).map(_.line.id.toUpperCase).toSet
        else Set.empty[String]
      multiInstruction = ChatPromptBuilder.buildApprovedLinesInstruction(
        approved,
        lightMaxChars = c.lightReplyMaxChars,
        deepMaxChars = deepCharBudget,
        allowSkip = allowSkip,
      )
      prompt = ChatPromptBuilder.build(
        persona = c.persona,
        history = hist,
        current = event,
        botSelfId = event.selfId,
        personNote = note,
        personHeaderOverride = bits.socialHeaderOverride,
        expressionHabits = expr,
        jargonHints = jargon,
        focusContext = focus,
        eventMemory = bits.eventMemory,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap,
        personaFacts = facts,
        preferenceMemory = bits.preferenceMemory,
        preferenceHeaderOverride = bits.preferenceHeaderOverride,
        netSenseMemory = bits.netSenseMemory,
        netSenseHeaderOverride = bits.netSenseHeaderOverride,
        webSearch = searchOn,
        vision = hasVision,
        currentTextOverride = Some(dialoguePrep.currentText),
        redactHistoryImages = visionOn,
        replyRules = c.replyRulesPrompt,
        multiLineInstruction = Some(multiInstruction).filter(_.nonEmpty),
        multiLineMode = approved.sizeIs >= 2,
        preferredNamesByQQ = bits.preferredNamesByQQ,
        preparedDialogue = Some(dialoguePrep),
      )
      stallHard = TopicStallTracker.shared.replyHardHint(chat.serialize)
      user = {
        val base =
          if (deepThink) prompt.user + ChatFallbackService.DeepThinkUserHint
          else prompt.user
        val withAttr =
          if (visionAttribution.isEmpty) base
          else s"$base\n\n$visionAttribution"
        if (stallHard.isEmpty) withAttr else s"$withAttr\n\n$stallHard"
      }
      baseTokenBudget =
        if (deepThink) c.reflectMaxTokens
        else if (approved.sizeIs >= 2)
          math.max(c.maxTokensRich, c.maxTokens * approved.size)
        else if (approved.headOption.exists(_.action == LineAction.Light))
          math.min(c.maxTokens, 96)
        else
          ChatFallbackService.tokenBudget(c, rich = hasVision, webSearch = searchOn)
      tokenBudget =
        bits.recapMaxTokens.map(n => math.max(baseTokenBudget, n)).getOrElse(baseTokenBudget)
      (photoSenders, nonPhotoSpeakers) = ImageAttributionGuard.collectSpeakerSets(
        history = hist,
        current = event,
        botSelfId = event.selfId,
        preferredNamesByQQ = visionPreferred,
        photoSlots = dialoguePrep.photoSlots,
      )
      reply <- completeWithAttributionGuard(
        system = prompt.system,
        user = user,
        tokenBudget = tokenBudget,
        webSearch = searchOn,
        images = ChatFallbackService.toLabeledImages(images),
        imageDetail = c.visionDetail,
        deepThink = deepThink,
        photoSenders = photoSenders,
        nonPhotoSpeakers = nonPhotoSpeakers,
      )
      parsedLines = ReplyBubbles.parseMultiLineOutput(reply, approved)
      (skippedParsed, keptParsed) = parsedLines.partition { case (item, rawText) =>
        skippableLineIds.contains(item.line.id.toUpperCase) && ReplySkipGuard.isSkipResponse(rawText)
      }
      _ <-
        if (skippedParsed.nonEmpty)
          ZIO.logInfo(s"多线生成主动跳过（非对Bot）：${skippedParsed.map(_._1.line.id).mkString("、")}")
        else ZIO.unit
      ownLines = ReplyEcho.recentOwn(history, event.selfId)
      rawBubbles = keptParsed.flatMap { case (item, rawText) =>
        val lineParts = (item.action match {
          case LineAction.Light =>
            ChatFallbackService.formatPlainReply(
              rawText,
              c.lightReplyMaxChars,
              splitInTwo = false,
              maxLines = 1,
              softJunkGuard = false,
            )
          case _ =>
            val maxL = if (approved.sizeIs >= 2) 2 else if (bits.isRecap) 12 else 4
            if (deepThink)
              ChatFallbackService.formatDeepThinkReply(
                rawText,
                deepCharBudget,
                c.splitReplyInTwo,
                maxLines = maxL,
                softJunkGuard = c.softJunkGuard,
              )
            else
              ChatFallbackService.formatPlainReply(
                rawText,
                deepCharBudget,
                c.splitReplyInTwo,
                maxLines = maxL,
                softJunkGuard = c.softJunkGuard,
              )
        }).filterNot(p =>
          ImageAttributionGuard.findMisattributedSpeaker(p, photoSenders, nonPhotoSpeakers).isDefined,
        )
        val lineJoined = lineParts.mkString("\n")
        if (lineParts.isEmpty || ReplyEcho.tooClose(lineJoined, ownLines)) Nil
        else {
          val quotePrefix =
            if (!item.line.isLatest && c.quoteReplyWhenInterleaved && item.line.lastMessageId > 0L)
              s"[CQ:reply,id=${item.line.lastMessageId}] "
            else ""
          lineParts.zipWithIndex.map { case (part, idx) =>
            ChatFallbackService.OutboundBubble(
              outboundText = if (idx == 0) s"$quotePrefix$part" else part,
              plainText = part,
              targetSenderId = item.line.lastSenderId,
            )
          }
        }
      }
      totalCap = if (bits.isRecap) 12 else 4
      bubbles = rawBubbles.take(totalCap)
      cleaned = bubbles.map(_.plainText).mkString("\n")
      emoji <- pickEmoji(cleaned, c)
      firstDelay =
        if (bubbles.isEmpty) 0L
        else if (pace) TypingDelay.millis(bubbles.head.plainText, c.typingCharsPerSec, c.typingMaxMs)
        else 0L
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          if (isCatchUp)
            ZIO.logInfo(s"离开补看结果（实际发出=0条，已有更新回复）：群=${chat.serialize}")
          else ZIO.logDebug("已有更新的回复，丢掉这轮多线回复")
        else if (bubbles.isEmpty)
          if (isCatchUp)
            ZIO.logInfo(s"离开补看结果（实际发出=0条，生成为空或命中复读）：群=${chat.serialize}")
          else ZIO.logDebug("多线生成为空或命中复读，跳过发送")
        else
          scheduleSend(chat, firstDelay, handoff) {
            deliverMultiLineBubbles(
              event = event,
              chat = chat,
              bubbles = bubbles,
              emoji = emoji,
              placeholder = placeholder,
              justSaid = justSaid,
              engine = engine,
              c = c,
              replyToken = replyToken,
              deepThink = deepThink,
              isCatchUp = isCatchUp,
            )
          }
    } yield ()
  }
}
