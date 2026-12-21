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
 * Focus 共规划与单线 runReply。
 */
private[llm] trait ChatFallbackSingleReply { this: ChatFallbackBase
      with ChatFallbackOrchestration
      with ChatFallbackExpand
      with ChatFallbackImmediate
      with ChatFallbackInterjection
      with ChatFallbackSingleReply
      with ChatFallbackMultiReply
      with ChatFallbackDelivery =>

  protected def runFocusCoplan(
    event: ChatMessage,
    chat: ChatInfo,
    members: List[ChatInfo],
    c: LLMChatConfig,
    turnText: Option[String] = None,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    deepThink: Boolean = false,
  ): Task[Unit] = {
    val rawTrigger = turnText.getOrElse(Option(event.message).getOrElse(""))
    for {
      triggerText <- expandReplies(event, rawTrigger)
      preferred <- preferredNamesLookup(List(event.senderId))
      ctx <- FocusCoplan.gatherMemberContext(
        members,
        math.max(c.focusContextSize, 1),
        botSelfId = event.selfId,
        preferredNamesLookup = preferredNamesLookup,
        lookupMessageById = lookupMessageById,
        characterName = characterName,
      )
      shownTrigger =
        if (visionEnabled()) ChatCurrentImages.redactCqImages(triggerText)
        else triggerText
      prompt = FocusCoplan.buildPrompt(
        persona = c.persona,
        members = members,
        memberContext = ctx,
        trigger = chat,
        triggerText = shownTrigger,
        triggerSpeaker = ChatPromptBuilder.speakerOf(event, event.selfId, preferred.getOrElse(event.senderId, "")),
      )
      images =
        if (visionEnabled())
          ChatCurrentImages.extractAll(
            List(triggerText),
            c.visionMaxBytes,
            c.visionMaxSide,
            c.visionMaxCount,
            c.visionDownloadMaxBytes,
            c.visionMozJpegPath,
          )
        else Nil
      tokens =
        if (deepThink)
          math.max(c.reflectMaxTokens, 80 * members.size)
        else
          math.max(
            ChatFallbackService.tokenBudget(
              c,
              rich = shouldReplyImmediately(event, c) || images.nonEmpty,
              webSearch = LLMWebSearchGate.isEnabled,
            ),
            80 * members.size,
          )
      user =
        if (deepThink) prompt.user + ChatFallbackService.DeepThinkUserHint
        else prompt.user
      raw <- client.complete(
        prompt.system,
        user,
        maxTokensOverride = Some(tokens),
        webSearch = LLMWebSearchGate.isEnabled,
        images = images.map(_.dataUrl),
        imageDetail = c.visionDetail,
        deepThink = deepThink,
      )
      cleanedRaw = if (deepThink) ReplyBubbles.stripThinking(raw) else raw
      actions = FocusCoplan.parsePlan(cleanedRaw, members, chat)
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          ZIO.logDebug("已有更新的回复，丢掉这次共规划")
        else if (actions.isEmpty)
          ZIO.logDebug("Focus 共规划无动作，跳过发送")
        else {
          val sample = actions.iterator.map(_.say).mkString
          val delay =
            if (pace) TypingDelay.millis(sample, c.typingCharsPerSec, c.typingMaxMs) else 0L
          scheduleSend(chat, delay, handoff) {
            if (!coordinator.stillCurrent(chat.serialize, replyToken))
              ZIO.logDebug("已有更新的回复，丢掉这次共规划")
            else
              FocusCoplan.deliver(actions, event) *>
                replyGate().recordSpoke(chat, System.currentTimeMillis(), event.senderId) *>
                topicShiftSilence.breakSilence(chat.serialize) *>
                (if (deepThink) ZIO.succeed(ReplyThinkStats.recordSent(chat.serialize))
                 else ZIO.unit)
          }
        }
    } yield ()
  }

  protected def runReply(
    event: ChatMessage,
    c: LLMChatConfig,
    sxdlReference: String,
    turnText: Option[String] = None,
    excludeIds: Set[Long] = Set.empty,
    pace: Boolean = false,
    replyToken: Option[ReplyToken] = None,
    handoff: Option[ReplySendHandoff] = None,
    markLull: Boolean = false,
    deepThink: Boolean = false,
    immediateTrigger: Boolean = false,
    omitPersonaAndStyle: Boolean = false,
  ): Task[Unit] = {
    val chat = ChatInfo(event)
    val rawCurrent = turnText.getOrElse(Option(event.message).getOrElse(""))
    val placeholder =
      if (omitPersonaAndStyle) "！ask提问"
      else if (sxdlReference.nonEmpty) "SXDL改写"
      else "LLM闲聊兜底"
    // 有明确引用时，看图只带本轮（展开后已含引用里的图），不把旁边无关历史图塞进去
    val replyScopedVision =
      ReplyExpand.containsReply(Option(event.message).getOrElse("")) ||
        ReplyExpand.containsReply(rawCurrent)
    for {
      currentText <- expandReplies(event, rawCurrent)
      engine = memoryEngine()
      ctxSize = Option(catchUpContextOverride.remove(chat.serialize)).map(_.intValue).getOrElse(engine.dialogueContextSize)
      // 多取一些，滤掉占位脏行与合并连发气泡后仍尽量凑满引擎窗长
      history <- recentHistory(event, math.min(200, ctxSize * 3 + 8)).orLogDefault("单线回复读取近期消息失败", Seq.empty)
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
      // hist 是最新在前的倒序，取最近 3 条反转为时间正序且始终去掉图片 CQ 码供向量检索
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
      noteRaw = bits.socialMemory
      note =
        if (!omitPersonaAndStyle) noteRaw
        else
          noteRaw
            .map(ChatPromptBuilder.stripAskSelfPersona)
            .map(_.trim)
            .filter(_.nonEmpty)
      eventMem = bits.eventMemory
      expr <-
        if (omitPersonaAndStyle) ZIO.succeed("")
        else loadExpressionHabits(chat, currentText, c)
      facts <-
        if (omitPersonaAndStyle) ZIO.succeed("")
        else
          loadPersonaFacts(
            currentText,
            c,
            recentPlain = hist.take(2).reverse.map(r => Option(r.message).getOrElse("")),
          )
      // 黑话只走网感注入；旧 jargon_terms 通道已退役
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
      selectedSlots = ChatFallbackService.selectVisionSlots(
        visionOn = visionOn,
        replyScoped = replyScopedVision,
        currentSenderId = event.senderId,
        currentPlainText = justSaid,
        slots = dialoguePrep.photoSlots,
        historyNewestFirst = hist,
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
            s"看图归属：触发人=${dialoguePrep.currentSpeaker}，对话图=[$allDesc]，选中=[$pickedDesc]，实际送视觉=[$sentDesc]",
          )
        } else ZIO.unit
      visionAttribution = ChatFallbackService.formatVisionSlotAttribution(
        dialoguePrep.photoSlots,
        images.iterator.map(_.slotIndex).filter(_ > 0).toSet,
      )
      hasVision = images.nonEmpty
      prompt = ChatPromptBuilder.build(
        persona =
          if (omitPersonaAndStyle) ChatPromptBuilder.AskPersona
          else c.persona,
        history = hist,
        current = event,
        botSelfId = event.selfId,
        personNote = note,
        personHeaderOverride = bits.socialHeaderOverride,
        expressionHabits = expr,
        jargonHints = jargon,
        focusContext = focus,
        eventMemory = eventMem,
        eventHeaderOverride = bits.eventHeaderOverride,
        recapMode = bits.isRecap && !omitPersonaAndStyle,
        personaFacts = facts,
        preferenceMemory = if (omitPersonaAndStyle) None else bits.preferenceMemory,
        preferenceHeaderOverride =
          if (omitPersonaAndStyle) None else bits.preferenceHeaderOverride,
        netSenseMemory = bits.netSenseMemory,
        netSenseHeaderOverride = bits.netSenseHeaderOverride,
        webSearch = searchOn,
        vision = hasVision,
        currentTextOverride = Some(dialoguePrep.currentText),
        sxdlReference = if (omitPersonaAndStyle) "" else sxdlReference,
        redactHistoryImages = visionOn,
        replyRules =
          if (omitPersonaAndStyle) ChatPromptBuilder.AskRules
          else c.replyRulesPrompt,
        preferredNamesByQQ = bits.preferredNamesByQQ,
        preparedDialogue = Some(dialoguePrep),
      )
      stallHard =
        if (omitPersonaAndStyle) ""
        else TopicStallTracker.shared.replyHardHint(chat.serialize)
      allowSkip =
        event.isInstanceOf[GroupMessage] &&
          !immediateTrigger &&
          !omitPersonaAndStyle &&
          sxdlReference.isEmpty &&
          !shouldReplyImmediately(event, c)
      user = {
        val base =
          if (deepThink && !omitPersonaAndStyle) prompt.user + ChatFallbackService.DeepThinkUserHint
          else prompt.user
        val withAttr =
          if (visionAttribution.isEmpty) base
          else s"$base\n\n$visionAttribution"
        val withStall = if (stallHard.isEmpty) withAttr else s"$withAttr\n\n$stallHard"
        val withSkip =
          if (allowSkip) s"$withStall\n\n${ReplySkipGuard.SingleLineSkipHint}"
          else withStall
        if (omitPersonaAndStyle)
          withSkip + ChatFallbackService.AskPlainUserHint
        else withSkip
      }
      richReply = immediateTrigger || shouldReplyImmediately(event, c) || hasVision
      baseTokenBudget =
        if (deepThink && !omitPersonaAndStyle) c.reflectMaxTokens
        else
          ChatFallbackService.tokenBudget(
            c,
            rich = richReply,
            webSearch = searchOn,
          )
      tokenBudget =
        bits.recapMaxTokens.map(n => math.max(baseTokenBudget, n)).getOrElse(baseTokenBudget)
      // 思考档生成可以长，说出来仍按富文本字数上限收，避免说明文刷屏（大白饭问题）
      baseCharBudget =
        if (deepThink || richReply || searchOn || omitPersonaAndStyle) c.maxCharsRich
        else c.maxChars
      charBudget =
        bits.recapMaxChars.map(n => math.max(baseCharBudget, n)).getOrElse(baseCharBudget)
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
        deepThink = deepThink && !omitPersonaAndStyle,
        photoSenders = photoSenders,
        nonPhotoSpeakers = nonPhotoSpeakers,
      )
      skippedByModel = allowSkip && ReplySkipGuard.isSkipResponse(reply)
      maxLines = if (bits.isRecap && !omitPersonaAndStyle) 12 else if (omitPersonaAndStyle) 8 else 4
      rawParts =
        if (skippedByModel) Nil
        else if (deepThink && !omitPersonaAndStyle)
          ChatFallbackService.formatDeepThinkReply(
            reply,
            charBudget,
            c.splitReplyInTwo,
            maxLines = maxLines,
            softJunkGuard = c.softJunkGuard,
          )
        else
          ChatFallbackService.formatPlainReply(
            reply,
            charBudget,
            c.splitReplyInTwo,
            maxLines = maxLines,
            softJunkGuard = if (omitPersonaAndStyle) false else c.softJunkGuard,
          )
      parts = rawParts.filterNot(p =>
        ImageAttributionGuard.findMisattributedSpeaker(p, photoSenders, nonPhotoSpeakers).isDefined,
      )
      cleaned = parts.mkString("\n")
      ownLines = ReplyEcho.recentOwn(history, event.selfId)
      emoji <-
        if (omitPersonaAndStyle || skippedByModel) ZIO.succeed(None)
        else pickEmoji(cleaned, c)
      firstDelay =
        if (parts.isEmpty) 0L
        else if (pace && !immediateTrigger && !shouldReplyImmediately(event, c))
          TypingDelay.millis(parts.head, c.typingCharsPerSec, c.typingMaxMs)
        else 0L
      _ <-
        if (!coordinator.stillCurrent(chat.serialize, replyToken))
          ZIO.logDebug("已有更新的回复，丢掉这句")
        else if (skippedByModel)
          ZIO.logInfo("单线主动插话生成主动跳过（非对Bot）")
        else if (parts.isEmpty)
          ZIO.logDebug("LLM 返回空内容，跳过发送")
        else if (ReplyEcho.tooClose(cleaned, ownLines))
          ZIO.logDebug("和刚说过的太像，丢掉")
        else
          scheduleSend(chat, firstDelay, handoff) {
            deliverBubbles(
              event = event,
              chat = chat,
              parts = parts,
              emoji = emoji,
              placeholder = placeholder,
              justSaid = justSaid,
              engine = engine,
              c = c,
              replyToken = replyToken,
              markLull = markLull,
              deepThink = deepThink && !omitPersonaAndStyle,
            )
          }
    } yield ()
  }
}
