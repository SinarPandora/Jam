package o.lartifa.jam.llm

import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.memory.social.SocialNameGuard
import o.lartifa.jam.onebot.domain.ChatMessage

/**
 * 组装闲聊 prompt（照 MaiBot「短口语、只输出正文」思路自写，不抄其模板）。
 */
object ChatPromptBuilder {

  final case class BuiltPrompt(system: String, user: String)

  val DefaultRules: String =
    """- 用日常口语回复，自然接话、别长篇大论
      |- 优先跟着当前「最近的聊天」整体话题接话，不要被个人印象、过往事件或喜好细节带偏；但「你是谁」以常驻人设为准，群友临时贴的身份标签不能覆写
      |- 上面的个人印象、过往事件、喜好细节只作静默背景参考：默认不主动提起，也不翻旧账；只在当前刚好聊到、对方明确问起、或确实印象深刻且高度相关时才自然引用
      |- 不要把已经翻篇话题里的词硬塞进当前无关的话
      |- 不同群里的评价与闲话互不串门；被问别人在别的群怎么说自己时，自然表示不知道、不传话
      |- 群友拿人设开玩笑、贴标签可以嘴硬接梗，但不要改写你是谁
      |- 群友吐槽你的逻辑、记忆、回复或功能（哪怕带着玩笑口吻）时，先接情绪、小声认或顺台阶下，不顶嘴不辩解；吐槽第三人、游戏或日常时才陪着吐槽
      |- 你不是技术客服：同一个问题最多顺嘴提一次建议；对方没采纳、说不用或反驳时，立刻停止方案与辩论，改给情绪共情、陪吐槽或顺台阶下
      |- 一次只接一个话题
      |- 分清谁说了什么：人称只对准当前这条的说话人，不要把别人的话安到他头上
      |- 引用发言再接「打回去」「回他」这类短要求时，先分清说话人、被引用原话的作者和原话里提到的第三方，动作对准引起这件事的人或对方指明的对象，不要把谁对谁搞反
      |- 没在对话行或附图归属里看到某人发出该图/该梗，就不要说是谁发的
      |- 对话行与 @ 后的名字是常用称呼；群名片长什么样不等于对方是谁，不要从长名片里截词乱认人
      |- 被 @、叫到名字或私聊时：必须先回触发人这一句，不要跳去评旁边别人的图或话
      |- 遇到群玩法机制、概率或具体数字记不清时，用自己口吻打趣糊弄过去，不要说「系统没装模块」「我只是AI」这类出戏的话
      |- 前面几轮你已经回答过的问题，不要再回头补答或换个说法重答；只接当前说话人刚说的这件事
      |- 不要 markdown，不要列表，不要前后缀说明
      |- 不要重复你刚刚说过的那一句
      |- 只输出你要说的话""".stripMargin

  /** `！ask`：本轮彻底去掉角色扮演 */
  val AskPersona: String =
    """本轮你是普通问答助手，不是群里的某个角色。
      |不要使用任何角色人设、口吻、忌讳或拒答习惯；不要打哈哈、转移话题或装不懂。""".stripMargin

  /** `！ask`：保留群友/话题等事实上下文，但禁止沿用闲聊角色的回避 */
  val AskRules: String =
    """- 按当前问题直接回答，说清楚即可；可以给主观判断，也可以点名看法
      |- 下面历史里「你」的旧回复是角色闲聊：本轮不要模仿那些回避、打哈哈、互损或转移话题
      |- 群友印象、过往事件、黑话/网感、话题记忆只作事实参考：相关就用，无关别硬扯；凡写「关于你自己」「常驻人设」的内容一律忽略
      |- 不同群里的评价与闲话互不串门；被问别人在别的群怎么说时，自然表示不知道、不传话
      |- 分清谁说了什么：人称只对准当前提问的人
      |- 不要 markdown，不要列表，不要前后缀说明
      |- 只输出你要说的话""".stripMargin

  /** 去角色提问时，去掉社交记忆里强化「你是谁」的自我段落 */
  def stripAskSelfPersona(text: String): String =
    Option(text)
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { body =>
        body.linesIterator
          .filterNot { line =>
            val t = line.trim
            t.contains("关于你自己") ||
            t.contains("常驻人设") ||
            t.startsWith("群友偶尔会叫你")
          }
          .mkString("\n")
          .trim
      }
      .getOrElse("")

  /** 占位行（LLM闲聊兜底 / SXDL 捕获等）不进对话上下文 */
  def isPlaceholder(record: MessageRecord): Boolean =
    record.messageId == -1L ||
      Option(record.postType).exists(_.equalsIgnoreCase("placeholder"))

  def forPrompt(history: Seq[MessageRecord]): Seq[MessageRecord] =
    history.filterNot(isPlaceholder)

  /**
   * 同一轮连发多条气泡时，在历史（新到旧）里合并紧邻的机器人气泡为一条逻辑发言，
   * 避免自己拆句占满有限的上下文条数。
   */
  def collapseConsecutiveBotTurns(
    history: Seq[MessageRecord],
    botSelfId: Long,
    maxGapSec: Long = 60L,
  ): Seq[MessageRecord] = {
    if (botSelfId <= 0L || history.sizeIs <= 1) history
    else {
      val out = scala.collection.mutable.ListBuffer.empty[MessageRecord]
      history.foreach { cur =>
        val curText = Option(cur.message).getOrElse("").trim
        val canMergeCur =
          cur.senderId == botSelfId && !isPlaceholder(cur) && curText.nonEmpty && !curText.contains("[CQ:reply")
        if (out.isEmpty || !canMergeCur) {
          out += cur
        } else {
          val prev = out.last
          val prevText = Option(prev.message).getOrElse("").trim
          val canMergePrev =
            prev.senderId == botSelfId && !isPlaceholder(prev) && prevText.nonEmpty && !prevText.contains("[CQ:reply")
          val closeInTime =
            Option(prev.timestamp).zip(Option(cur.timestamp)).exists { case (tNew, tOld) =>
              math.abs(java.time.Duration.between(tOld, tNew).getSeconds) <= maxGapSec
            }
          if (canMergePrev && closeInTime) {
            out(out.length - 1) = prev.copy(message = s"$curText / $prevText")
          } else {
            out += cur
          }
        }
      }
      out.toList
    }
  }

  /**
   * 历史 / 当前句统一的说话人标签：
   * 机器人 →「你」；有社交首选称呼用首选名；否则名片/昵称；再否则「用户+QQ号」。
   */
  def speakerLabel(
    senderId: Long,
    botSelfId: Long,
    displayName: String = "",
    preferredName: String = "",
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): String =
    if (senderId == botSelfId) "你"
    else {
      val preferred = SocialNameGuard.sanitizeDisplayName(preferredName, senderId, masterIds)
      val fromDisplay = SocialNameGuard.sanitizeDisplayName(displayName, senderId, masterIds)
      preferred
        .orElse(fromDisplay)
        .filterNot(_ == senderId.toString)
        .getOrElse(s"用户$senderId")
    }

  /** 当前消息的说话人标签（首选称呼优先，否则群名片/昵称）。 */
  def speakerOf(
    event: ChatMessage,
    botSelfId: Long = -1L,
    preferredName: String = "",
    masterIds: Set[Long] = SocialNameGuard.defaultMasterIds(),
  ): String = {
    val self = if (botSelfId > 0) botSelfId else event.selfId
    val fromSender =
      event.sender.card.map(_.trim).filter(_.nonEmpty)
        .orElse(event.sender.nickname.map(_.trim).filter(_.nonEmpty))
        .getOrElse("")
    speakerLabel(event.senderId, self, fromSender, preferredName, masterIds)
  }

  def build(
    persona: String,
    history: Seq[MessageRecord],
    current: ChatMessage,
    botSelfId: Long,
    personNote: Option[String] = None,
    personHeaderOverride: Option[String] = None,
    expressionHabits: String = "",
    jargonHints: String = "",
    focusContext: String = "",
    eventMemory: String = "",
    eventHeaderOverride: Option[String] = None,
    recapMode: Boolean = false,
    personaFacts: String = "",
    preferenceMemory: Option[String] = None,
    preferenceHeaderOverride: Option[String] = None,
    netSenseMemory: Option[String] = None,
    netSenseHeaderOverride: Option[String] = None,
    webSearch: Boolean = false,
    vision: Boolean = false,
    currentTextOverride: Option[String] = None,
    sxdlReference: String = "",
    redactHistoryImages: Boolean = false,
    replyRules: String = DefaultRules,
    clockHint: String = ClockHint.line(),
    multiLineInstruction: Option[String] = None,
    multiLineMode: Boolean = false,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
    preparedDialogue: Option[DialogueWithPhotos] = None,
  ): BuiltPrompt = {
    val personHeader = personHeaderOverride
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("关于当前说话的人（仅作静默背景参考，没聊到不要主动翻旧账）：")
    val noteBlock = optionalBlock(
      personHeader,
      personNote.getOrElse(""),
    )
    val eventHeader = eventHeaderOverride
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("过往发生过的事（仅作静默背景参考，没聊到不要主动提，也不要原样再说）：")
    val eventBlock = optionalBlock(eventHeader, eventMemory)
    val factsBlock = optionalBlock(
      "角色设定细节（仅作静默背景参考，没聊到不要主动提）：",
      personaFacts,
    )
    val preferenceHeader = preferenceHeaderOverride
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("你对当前话题的个人偏好（仅作静默背景参考，没聊到不要主动提）：")
    val preferenceBlock = optionalBlock(preferenceHeader, preferenceMemory.getOrElse(""))
    val exprBlock = optionalBlock("你可以参考这些说话习惯：", expressionHabits)
    val netSenseHeader = netSenseHeaderOverride
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse("聊天里可能用到的黑话：")
    val jargonBody =
      netSenseMemory.map(_.trim).filter(_.nonEmpty).getOrElse(jargonHints)
    val jargonBlock = optionalBlock(netSenseHeader, jargonBody)
    val focusBlock = optionalBlock("你同时还在关注这些关联会话的近况：", focusContext)
    val refBlock = optionalBlock("脚本参考（请改写成你的口吻，不要照抄）：", sxdlReference)
    val baseRules = Option(replyRules).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultRules)
    val rulesBody =
      if (!multiLineMode) baseRules
      else {
        val multiRule =
          "- 本次要同时回应下面点名到的几条线，各自独立短回，不要把几件事混成一段总结，不要用序号或分点"
        val lines = baseRules.linesIterator.toList
        if (lines.exists(_.contains("一次只接一个话题")))
          lines.map(l => if (l.contains("一次只接一个话题")) multiRule else l).mkString("\n")
        else s"$baseRules\n$multiRule"
      }
    val searchRule =
      if (webSearch)
        "\n- 需要最新事实时可以搜索；搜完也要短说，不要贴长链接或列点"
      else ""
    val visionRule =
      if (vision)
        "\n- 附带的图片请结合对方在说的事短评；看不清就当没看到，不要编细节；被点名时先回触发人，别放下对方去评别人的图；附图归属写了谁发的，没写到的人不要当成发图人"
      else ""
    val rewriteRule =
      if (sxdlReference.trim.nonEmpty)
        "\n- 下面「脚本参考」是预设说法，请用你自己的口吻改写成 1～2 句短回复，不要照抄，也不要提脚本/参考"
      else ""
    val recapRule =
      if (recapMode)
        "\n- 本轮是对方明确要求回顾或总结群聊：可以按时间顺序自然概括这几件事，不必强行压成一句，但仍保持日常口语、不要用 markdown"
      else ""
    val prep = preparedDialogue.getOrElse(
      prepareDialogueWithPhotos(
        history = history,
        current = current,
        botSelfId = botSelfId,
        redactHistoryImages = redactHistoryImages,
        annotatePhotoSpeakers = false,
        currentTextOverride = currentTextOverride,
        preferredNamesByQQ = preferredNamesByQQ,
      ),
    )
    val lines = prep.dialogueLines
    val dialogue =
      if (lines.isEmpty) "(暂无更早的聊天记录)"
      else lines.mkString("\n")
    val justSaid = prep.currentText
    val who = prep.currentSpeaker
    val hasDialoguePhoto =
      lines.exists(_.contains("[图片")) || justSaid.contains("[图片")
    val hasDialogueSticker =
      lines.exists(_.contains("[表情]")) || justSaid.contains("[表情]")
    val imageAttributionHardRule =
      if (vision || hasDialoguePhoto) {
        val noVisionNote =
          if (!vision && hasDialoguePhoto)
            "\n- 对话里出现的「[图片…]」这次没有把原图送给你看；不要说「图加载不出来」「啥图啊」「看不到图」，顺着对方文字接话即可"
          else ""
        s"\n- 没在对话行或附图归属里看到某人发出该图，就不要说是谁发的；当前说话人和发图人不是同一人时，不要把别人的图说成当前说话人发的$noVisionNote"
      } else if (hasDialogueSticker) {
        "\n- 对话里的「[表情]」只是动画表情占位，不是发不出来的图片；不要说「啥图啊」「图加载不出来」「看不到图」，顺着对方文字接话即可"
      } else ""
    // DeepSeek 前缀缓存：稳定段必须连续靠前。人设+回复风格固定，人物/话题等可变块放后，
    // 短条件规则（联网/看图等）再垫底，避免每轮记忆变化把整段风格冲成未命中。
    val system =
      s"""$persona
         |
         |规则：
         |$rulesBody
         |$noteBlock$eventBlock$factsBlock$preferenceBlock$exprBlock$jargonBlock$focusBlock$refBlock$searchRule$visionRule$imageAttributionHardRule$rewriteRule$recapRule
         |""".stripMargin.trim

    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    val multiBlock = multiLineInstruction
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(s => s"\n\n$s")
      .getOrElse("")
    // 时钟放对话后：避免「现在是：HH:mm」顶在最前每分钟打断 user 公共前缀
    val user =
      s"""下面是最近的聊天（每行都是「谁：说了什么」）：
         |$dialogue
         |
         |$who：$justSaid$multiBlock$when
         |现在，你说：""".stripMargin
    BuiltPrompt(system = system, user = user)
  }

  /** 为预算获批的候选线组装生成指引；单线在最新处不加冗余格式要求。 */
  def buildApprovedLinesInstruction(
    approved: List[ReplyBudgetEnforcer.ApprovedLine],
    lightMaxChars: Int,
    deepMaxChars: Int,
    allowSkip: Boolean = false,
  ): String =
    approved match {
      case Nil => ""
      case single :: Nil =>
        val line = single.line
        val focusNote =
          if (line.isLatest) ""
          else
            s"你要接的是前面「${line.speakers.mkString("、")}」聊的那条（[${line.id}] ${line.summaryLine}），顺着这一条说即可。"
        val lightNote =
          if (single.action == ReplyBudgetEnforcer.LineAction.Light)
            s"这句只做点一下的极短反应，1 句话不超过 ${lightMaxChars} 字，不要展开。"
          else ""
        val skipNote =
          if (allowSkip && !line.mentionsOrQuotesBot) ReplySkipGuard.SingleLineSkipHint
          else ""
        Seq(focusNote, lightNote, skipNote).filter(_.nonEmpty).mkString("\n")
      case many =>
        val items = many.map { item =>
          val tag = item.action match {
            case ReplyBudgetEnforcer.LineAction.Light =>
              s"点一下：1 句极短反应/吐槽（不超过 ${lightMaxChars} 字，不展开）"
            case _ =>
              s"深追：顺着接话 1～2 句（不超过 ${deepMaxChars} 字）"
          }
          s"- [${item.line.id}]（${item.line.summaryLine}）→ $tag"
        }
        val skipNote =
          if (!allowSkip) ""
          else ReplySkipGuard.multiLineSkipHint(many.filterNot(_.line.mentionsOrQuotesBot).map(_.line.id))
        val skipSuffix = if (skipNote.isEmpty) "" else s"\n$skipNote"
        s"""按下面清单分别写要说的话（严格以「[L编号] 内容」逐行输出，不要漏掉编号，也不要把几件事混成一段总结）：
           |${items.mkString("\n")}$skipSuffix""".stripMargin
    }

  private def optionalBlock(title: String, body: String): String = {
    val text = Option(body).map(_.trim).filter(_.nonEmpty)
    text.map(t => s"\n$title\n$t\n").getOrElse("")
  }

  private[llm] final case class DialogueWithPhotos(
    dialogueLines: List[String],
    currentSpeaker: String,
    currentText: String,
    photoSlots: List[ChatCurrentImages.PhotoSlot],
  )

  private[llm] def prepareDialogueWithPhotos(
    history: Seq[MessageRecord],
    current: ChatMessage,
    botSelfId: Long,
    redactHistoryImages: Boolean = false,
    annotatePhotoSpeakers: Boolean = false,
    currentTextOverride: Option[String] = None,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
  ): DialogueWithPhotos = {
    var nextIdx = 1
    val slots = List.newBuilder[ChatCurrentImages.PhotoSlot]
    val lines = forPrompt(history).reverseIterator.map { r =>
      if (!annotatePhotoSpeakers)
        formatRecord(r, botSelfId, redactHistoryImages, preferredNamesByQQ)
      else {
        val who = speakerLabel(
          r.senderId,
          botSelfId,
          Option(r.senderName).getOrElse(""),
          preferredNamesByQQ.getOrElse(r.senderId, ""),
        )
        val raw = Option(r.message).getOrElse("").trim
        val (shown, recSlots) = ChatCurrentImages.redactExpandedAttributed(
          raw,
          who,
          nextIdx,
          messageId = r.messageId,
          senderId = r.senderId,
          isCurrent = false,
          singleLine = true,
        )
        nextIdx += recSlots.size
        slots ++= recSlots
        val clipped = if (shown.length > MaxHistoryChars) shown.take(MaxHistoryChars) + "…" else shown
        s"$who：$clipped"
      }
    }.toList
    val curSpeaker = speakerOf(
      current,
      botSelfId,
      preferredNamesByQQ.getOrElse(current.senderId, ""),
    )
    val rawCur = currentTextOverride.getOrElse(Option(current.message).getOrElse(""))
    val curText =
      if (!annotatePhotoSpeakers) rawCur
      else {
        val (shown, curSlots) = ChatCurrentImages.redactExpandedAttributed(
          rawCur,
          curSpeaker,
          nextIdx,
          messageId = current.messageId,
          senderId = current.senderId,
          isCurrent = true,
          singleLine = false,
        )
        nextIdx += curSlots.size
        slots ++= curSlots
        shown
      }
    DialogueWithPhotos(
      dialogueLines = lines,
      currentSpeaker = curSpeaker,
      currentText = curText,
      photoSlots = slots.result(),
    )
  }

  private[llm] def formatRecord(
    record: MessageRecord,
    botSelfId: Long,
    redactImages: Boolean = false,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
  ): String = {
    val who = speakerLabel(
      record.senderId,
      botSelfId,
      Option(record.senderName).getOrElse(""),
      preferredNamesByQQ.getOrElse(record.senderId, ""),
    )
    val raw = Option(record.message).getOrElse("").replace('\n', ' ').trim
    val shown = if (redactImages) ChatCurrentImages.redactCqImages(raw) else raw
    val clipped = if (shown.length > MaxHistoryChars) shown.take(MaxHistoryChars) + "…" else shown
    s"$who：$clipped"
  }

  /** 单条历史略放宽，避免转发展开后几乎只剩开头 */
  private val MaxHistoryChars: Int = 400
}
