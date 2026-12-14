package o.lartifa.jam.llm

import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.llm.memory.social.SocialNameGuard
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.pool.{JamContext, MessagePool, SocialMemoryPool}
import zio.{Task, ZIO}

/**
 * 闲聊回复整形、token 预算与发送人称呼查找：从 ChatFallbackService companion 外移。
 */
object ChatFallbackSupport {

  def defaultLookupMessage(messageId: Long): Task[Option[MessageRecord]] =
    if (messageId <= 0L) ZIO.succeed(None)
    else
      JamContext.messagePool
        .findByMessageId(messageId)
        .orLogDefault("按消息编号查本地记录失败", None)
        .flatMap {
          case some @ Some(_) => ZIO.succeed(some)
          case None =>
            ZIO
              .attemptBlocking {
                Option(JamContext.apiClient).flatMap(_.getMsg(messageId)).map { sm =>
                  MessageRecord(
                    id = 0L,
                    message = sm.rawMessage,
                    messageId = sm.messageId,
                    messageType = sm.messageType,
                    postType = "message",
                    rawMessage = sm.rawMessage,
                    selfId = 0L,
                    senderId = sm.userId,
                    groupId = sm.groupId,
                    senderName = sm.nickname,
                    timestamp = java.time.LocalDateTime.now(),
                  )
                }
              }
              .orLogDefault("按消息编号向协议端补查失败", None)
        }


  /** 与 PersonaFactsSync 相同的切行规则，供短设定常驻注入。 */
  private[llm] def formatInlinePersonaFacts(raw: String): String =
    Option(raw)
      .getOrElse("")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .filterNot(_.startsWith("#"))
      .filterNot(line => line.startsWith("【") && line.endsWith("】"))
      .map(_.take(400))
      .toSeq
      .distinct
      .map(line => s"- $line")
      .mkString("\n")

  /**
   * 认真思考轮追加在 user 末尾：心里可以想透，嘴上仍要像人设短聊。
   * 旧文曾写「不受平时简短限制、展开说透」，会冲走人设与回复风格（大白饭问题）。
   */
  val DeepThinkUserHint: String =
    """
      |先分清是谁在问什么。这轮可以在心里认真想，但说出来仍要像系统人设和回复风格里的你：短、口语、一次只接一个话题。
      |不要写成说明文或设定说明书；不要辩解自己是不是某个模型；群友对人设的评论可以嘴硬接梗，不要改写你是谁。
      |不要写出思考过程。""".stripMargin

  /** `！ask`：钉在 user 末尾，压过历史里的角色回避。 */
  val AskPlainUserHint: String =
    """
      |（系统：本轮是去角色提问。直接回答上面这个问题，不要用人设口吻，也不要回避。）""".stripMargin

  /** 剥掉思考标记后，按普通闲聊同样的字数与呼吸切分发出。 */
  def formatDeepThinkReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] =
    formatPlainReply(
      ReplyBubbles.stripThinking(raw),
      maxChars,
      splitInTwo,
      mergeProb,
      nextDouble,
      maxLines,
      softJunkGuard = softJunkGuard,
    )


  /**
   * 静音到期时看最近一条可进上下文的消息是不是自己：
   * 是 → 本轮冷场机会作废；跳过占位行。
   */
  def latestIsBotSelf(history: Seq[MessageRecord], selfId: Long): Boolean =
    ChatPromptBuilder
      .forPrompt(history)
      .headOption
      .exists(r => selfId > 0 && r.senderId == selfId)

  /**
   * `@` / 引用展开用人名：有社交首选称呼优先，否则退回最近一条非空 `sender_name`（群名片）。
   */
  def defaultLookupSenderName(
    chat: ChatInfo,
    senderId: Long,
    socialPool: SocialMemoryPool = SocialMemoryPool.shared,
    messagePool: MessagePool = JamContext.messagePool,
  ): Task[Option[String]] =
    if (senderId <= 0L) ZIO.succeed(None)
    else {
      val masters = SocialNameGuard.defaultMasterIds()
      socialPool
        .getProfile(senderId)
        .map(_.flatMap(p => SocialNameGuard.sanitizeDisplayName(p.preferredName, senderId, masters)))
        .orLogDefault("读取首选称呼失败", None)
        .flatMap {
          case some @ Some(_) => ZIO.succeed(some)
          case None =>
            messagePool
              .findLatestSenderName(chat, senderId)
              .map(_.flatMap(SocialNameGuard.sanitizeDisplayName(_, senderId, masters)))
        }
    }

  /** 批量取首选称呼，失败时当没有。 */
  def preferredNamesByQQ(
    qqIds: Iterable[Long],
    socialPool: SocialMemoryPool = SocialMemoryPool.shared,
  ): Task[Map[Long, String]] = {
    val ids = qqIds.iterator.filter(_ > 0).toList.distinct
    if (ids.isEmpty) ZIO.succeed(Map.empty)
    else {
      val masters = SocialNameGuard.defaultMasterIds()
      socialPool
        .getProfiles(ids)
        .map { profiles =>
          profiles.iterator
            .flatMap { case (k, v) =>
              SocialNameGuard.sanitizeDisplayName(v.preferredName, k, masters).map(k -> _)
            }
            .toMap
        }
        .orLogDefault("批量读取首选称呼失败", Map.empty)
    }
  }

  /**
   * 从近期消息记录拼 QQ→称呼；有 `preferredNamesByQQ` 时盖过群名片；机器人自己用角色名。
   */
  def senderNameResolver(
    history: Seq[MessageRecord],
    selfId: Long,
    characterName: String,
    preferredNamesByQQ: Map[Long, String] = Map.empty,
  ): Long => Option[String] = {
    val masters = SocialNameGuard.defaultMasterIds()
    val fromHist =
      history.iterator
        .flatMap { r =>
          val who = SocialNameGuard.sanitizeDisplayName(r.senderName, r.senderId, masters)
          who.map(r.senderId -> _)
        }
        .toMap
    val preferred =
      preferredNamesByQQ.iterator
        .flatMap { case (id, name) =>
          SocialNameGuard.sanitizeDisplayName(name, id, masters).map(id -> _)
        }
        .toMap
    val selfName = Option(characterName).map(_.trim).filter(_.nonEmpty)
    (id: Long) =>
      if (selfId > 0 && id == selfId) selfName.orElse(preferred.get(id)).orElse(fromHist.get(id))
      else preferred.get(id).orElse(fromHist.get(id))
  }

  /**
   * 批量补齐引用记录、查首选称呼，并展开记录列表中的 `[CQ:reply]` 与 `[CQ:at]`（引用机器人标成 `你`）。
   */
  def expandHistoryWithPreferred(
    records: Seq[MessageRecord],
    selfId: Long,
    characterName: String,
    extraNameIds: Iterable[Long] = Nil,
    extraTexts: Iterable[String] = Nil,
    preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] = ids => preferredNamesByQQ(ids),
    lookupMessageById: Long => Task[Option[MessageRecord]] = defaultLookupMessage,
  ): Task[(Seq[MessageRecord], Map[Long, String], Long => Option[String], Map[Long, MessageRecord])] = {
    val histById = records.iterator.filter(_.messageId > 0L).map(r => r.messageId -> r).toMap
    val replyIds =
      (records.iterator.map(r => Option(r.message).getOrElse("")) ++ extraTexts.iterator)
        .flatMap(ReplyExpand.extractIds)
        .toList
        .distinct
    val missingIds = replyIds.filterNot(histById.contains)
    ZIO
      .foreach(missingIds)(id => lookupMessageById(id).orLogDefault("按消息编号查引用记录失败", None).map(id -> _))
      .flatMap { fetched =>
        val quotedById = histById ++ fetched.iterator.collect { case (id, Some(rec)) => id -> rec }.toMap
        val nameIds =
          extraNameIds.toList :::
            records.iterator
              .flatMap(r => r.senderId :: ReplyExpand.extractAtQQIds(Option(r.message).getOrElse("")))
              .toList :::
            quotedById.values.iterator
              .flatMap(q => q.senderId :: ReplyExpand.extractAtQQIds(Option(q.message).getOrElse("")))
              .toList :::
            extraTexts.iterator.flatMap(ReplyExpand.extractAtQQIds).toList
        preferredNamesLookup(nameIds)
          .orLogDefault("批量查首选称呼失败", Map.empty)
          .map { preferred =>
            val nameOf =
              senderNameResolver(records ++ quotedById.values.toSeq, selfId, characterName, preferred)
            val expanded = records.map { r =>
              val raw = Option(r.message).getOrElse("")
              val out = ReplyExpand.expandForChat(
                raw,
                id =>
                  quotedById.get(id).map { q =>
                    val who =
                      if (selfId > 0L && q.senderId == selfId) "你"
                      else
                        nameOf(q.senderId)
                          .orElse(SocialNameGuard.sanitizeDisplayName(q.senderName, q.senderId))
                          .getOrElse(s"用户${q.senderId}")
                    val inner = ReplyExpand.expandMentions(Option(q.message).getOrElse(""), nameOf)
                    ReplyExpand.formatQuote(who, inner)
                  },
                nameOf,
              )
              r.copy(message = out)
            }
            (expanded, preferred, nameOf, quotedById)
          }
      }
  }


  /** 普通闲聊回复后处理：整理空白 → 按 maxChars 截断 → 可选按标点切句并概率两两合并 → 去掉每句结尾标点。 */
  def formatPlainReply(
    raw: String,
    maxChars: Int,
    splitInTwo: Boolean,
    mergeProb: Double = ReplyBubbles.DefaultMergeAdjacentProb,
    nextDouble: () => Double = () => scala.util.Random.nextDouble(),
    maxLines: Int = 4,
    softJunkGuard: Boolean = true,
  ): List[String] = {
    val body =
      Option(raw)
        .getOrElse("")
        .linesIterator
        .map(_.trim)
        .filter(_.nonEmpty)
        .take(math.max(1, maxLines))
        .mkString("\n")
    val one = ReplyBubbles.clipAtSentence(body, maxChars)
    if (one.isEmpty) Nil
    else {
      val parts =
        if (splitInTwo) ReplyBubbles.splitWithBreathing(one, mergeProb, nextDouble)
        else List(one)
      val cleaned =
        parts.map(ReplyBubbles.stripTrailingPunctuation).filter(_.nonEmpty)
      // 毛肚问题：碎成多条无意义短气泡时换成可读兜底（可用 soft_junk_guard 关掉）
      if (softJunkGuard) ReplyBubbles.guardTinyJunkParts(cleaned) else cleaned
    }
  }

  /** 短接用 maxTokens；点名 / 带图用 maxTokensRich；搜索至少 max(maxTokensRich, 240)。 */
  def tokenBudget(c: LLMChatConfig, rich: Boolean, webSearch: Boolean): Int = {
    val base = if (rich) math.max(c.maxTokens, c.maxTokensRich) else c.maxTokens
    if (webSearch) math.max(base, math.max(c.maxTokensRich, 240)) else base
  }
}
