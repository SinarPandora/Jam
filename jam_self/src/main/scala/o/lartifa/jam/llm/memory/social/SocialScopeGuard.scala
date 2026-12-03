package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.model.ChatInfo

/**
 * B 区跨群边界硬规则：程序层强制，不靠模型自觉。
 * - 本人不在场：不改好感/熟度/口吻，事实锁在来源会话
 * - 主观评价默认仅本群；称呼与中性偏好可跨群
 * - 关系默认仅本群；多群印证或主人可升全局
 * - Bot 自我档案：硬锁本名，不改熟度/好感/口吻；主人补充可全局，群友补充仅本群
 */
object SocialScopeGuard {

  def chatKey(chat: ChatInfo): String = {
    val t = Option(chat.chatType).map(_.trim).getOrElse("")
    if (t.isEmpty || chat.chatId <= 0) ""
    else chat.serialize
  }

  def isPrivateChat(chat: ChatInfo): Boolean =
    Option(chat.chatType).exists(_.equalsIgnoreCase("private"))

  /**
   * 对慢/快车道增量施加边界：presentSpeakers 为本批真实发言人 QQ（不含 Bot）。
   */
  def enforce(
    delta: SocialDelta,
    chat: ChatInfo,
    presentSpeakers: Set[Long],
    botSelfId: Long = 0L,
    botName: String = "",
    masterPresent: Boolean = false,
    otherKnownNames: Set[String] = Set.empty,
  ): SocialDelta = {
    val key = chatKey(chat)
    val otherNamesLower =
      (otherKnownNames ++ delta.profiles
        .filterNot(p => botSelfId > 0 && p.qqId == botSelfId)
        .flatMap(p => p.preferredName.toList))
        .map(_.trim.toLowerCase)
        .filter(_.nonEmpty)
    val profiles = delta.profiles.map { p =>
      if (botSelfId > 0 && p.qqId == botSelfId)
        enforceBotSelf(p, key, botName, masterPresent, otherNamesLower)
      else enforceProfile(p, key, presentSpeakers)
    }
    val relations = delta.relations.map { r =>
      val scoped = enforceRelation(r, key)
      val touchesBot = botSelfId > 0 && (r.userA == botSelfId || r.userB == botSelfId)
      if (touchesBot && masterPresent)
        scoped.copy(source = SocialKinds.SourceMaster, scope = SocialKinds.ScopeGlobal, sourceChat = "")
      else if (touchesBot)
        scoped.copy(scope = SocialKinds.ScopeChat, sourceChat = key)
      else scoped
    }
    delta.copy(profiles = profiles, relations = relations)
  }

  /** Bot 自我档案：本名硬锁、不计熟度/好感、不改口吻；屏蔽与其他群友重名的外号。 */
  def enforceBotSelf(
    d: SocialProfileDelta,
    sourceChat: String,
    botName: String,
    masterPresent: Boolean,
    otherNamesLower: Set[String] = Set.empty,
  ): SocialProfileDelta = {
    val lockedName = Option(botName).map(_.trim).filter(_.nonEmpty)
    val lockedLower = lockedName.map(_.toLowerCase)
    val facts =
      d.facts.map { f =>
        if (masterPresent)
          classifyFact(
            f.copy(source = SocialKinds.SourceMaster, privateToChat = false),
            sourceChat,
          )
        else forceChatScope(f.copy(source = SocialKinds.SourceAuto), sourceChat)
      }
    val safeAliases =
      d.addAliases
        .map(_.trim)
        .filter { a =>
          val lower = a.toLowerCase
          a.nonEmpty &&
          !lockedLower.contains(lower) &&
          !otherNamesLower.contains(lower)
        }
        .distinct
    d.copy(
      preferredName = lockedName,
      addAliases = safeAliases,
      familiarityDelta = 0,
      affinityDelta = 0,
      stance = None,
      facts = facts,
    )
  }

  def enforceProfile(
    d: SocialProfileDelta,
    sourceChat: String,
    presentSpeakers: Set[Long],
  ): SocialProfileDelta = {
    val present = presentSpeakers.contains(d.qqId)
    if (!present) {
      d.copy(
        familiarityDelta = 0,
        affinityDelta = 0,
        stance = None,
        facts = d.facts.map(forceChatScope(_, sourceChat)),
      )
    } else {
      d.copy(facts = d.facts.map(classifyFact(_, sourceChat)))
    }
  }

  def classifyFact(fact: SocialFactDraft, sourceChat: String): SocialFactDraft = {
    val kind = SocialKinds.normalizeKind(fact.kind)
    val source = SocialKinds.normalizeSource(fact.source)
    if (source == SocialKinds.SourceMaster) {
      fact.copy(
        kind = kind,
        source = source,
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
        privateToChat = false,
      )
    } else if (
      fact.privateToChat ||
      kind == SocialKinds.Impression ||
      sourceChat.isEmpty
    ) {
      forceChatScope(fact.copy(kind = kind, source = source), sourceChat)
    } else {
      // 本人在场的称呼 / 中性偏好允许跨群
      fact.copy(
        kind = kind,
        source = source,
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
        privateToChat = false,
      )
    }
  }

  def forceChatScope(fact: SocialFactDraft, sourceChat: String): SocialFactDraft =
    fact.copy(
      scope = SocialKinds.ScopeChat,
      sourceChat = sourceChat,
      privateToChat = true,
    )

  def enforceRelation(d: SocialRelationDelta, sourceChat: String): SocialRelationDelta = {
    val source = SocialKinds.normalizeSource(d.source)
    if (source == SocialKinds.SourceMaster) {
      d.copy(source = source, scope = SocialKinds.ScopeGlobal, sourceChat = "")
    } else {
      d.copy(
        source = source,
        scope = SocialKinds.ScopeChat,
        sourceChat = sourceChat,
      )
    }
  }

  /** 查询：事实是否应对当前查看会话可见。 */
  def factVisibleTo(scope: String, sourceChat: String, viewerChatKey: String): Boolean =
    SocialKinds.normalizeScope(scope) match {
      case SocialKinds.ScopeGlobal => true
      case _ =>
        viewerChatKey.nonEmpty &&
        Option(sourceChat).map(_.trim).exists(_ == viewerChatKey)
    }

  /**
   * 查询：关系是否应对当前查看会话可见。
   * 私聊只看全局且必须包含当前私聊对象；群聊看全局或本群。
   */
  def relationVisibleTo(
    scope: String,
    sourceChat: String,
    viewerChat: ChatInfo,
    userA: Long = 0L,
    userB: Long = 0L,
  ): Boolean = {
    val key = chatKey(viewerChat)
    if (isPrivateChat(viewerChat)) {
      val isGlobal = SocialKinds.normalizeScope(scope) == SocialKinds.ScopeGlobal
      val involvesPartner =
        (userA <= 0L && userB <= 0L) ||
          userA == viewerChat.chatId ||
          userB == viewerChat.chatId
      isGlobal && involvesPartner
    } else
      SocialKinds.normalizeScope(scope) match {
        case SocialKinds.ScopeGlobal => true
        case _ =>
          key.nonEmpty && Option(sourceChat).map(_.trim).exists(_ == key)
      }
  }

  def mergeSeenChats(existing: String, chatKey: String): List[String] = {
    val key = Option(chatKey).map(_.trim).filter(_.nonEmpty).toList
    SocialAliasCodec.decode(existing).map(_.trim).filter(_.nonEmpty) ++ key
  }.distinct

  /** 至少两个不同会话印证后升为全局。 */
  def shouldUpgradeRelationGlobal(seenChats: Iterable[String], source: String): Boolean =
    SocialKinds.normalizeSource(source) == SocialKinds.SourceMaster ||
      seenChats.iterator.map(_.trim).filter(_.nonEmpty).toSet.sizeIs >= 2
}
