package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, PrivateMessage}

/**
 * 立刻回 / 叫名检测：从 ChatFallbackService companion 外移的纯工具。
 */
object ChatFallbackTriggers {

  /**
   * 消息里点到角色名（character.name）时，与 @机器人 一样视为点名。
   * 空名不命中；子串匹配（「艾尔菲斯你看」也算）。
   */
  def mentionsCharacterName(message: String, characterName: String): Boolean = {
    val name = Option(characterName).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if (name.isEmpty) false
    else Option(message).exists(_.contains(name))
  }

  /**
   * 去前导空白后，角色名是否在消息首位（「艾尔菲斯，…」算直接叫她）。
   */
  def startsWithCharacterName(message: String, characterName: String): Boolean = {
    val name = Option(characterName).map(_.trim).filter(_.nonEmpty).getOrElse("")
    if (name.isEmpty) false
    else {
      val stripped = Option(message).map(_.replaceFirst("^\\s+", "")).getOrElse("")
      stripped.startsWith(name)
    }
  }

  /** 点名立刻回的分级：直接叫她 / 仅提名字 / 不当点名。 */
  sealed trait ImmediateKind
  object ImmediateKind {
    case object Direct extends ImmediateKind
    case object NameOnly extends ImmediateKind
    case object None extends ImmediateKind
  }


  /**
   * 群友用 QQ 引用回复指向机器人发过的消息，且未 @ 其他人时，视为直接向她搭话。
   */
  def isQuoteBotMessage(
    rawMessage: String,
    selfId: Long,
    quotedRecords: Seq[MessageRecord],
  ): Boolean = {
    val raw = Option(rawMessage).getOrElse("")
    selfId > 0L &&
    ReplyExpand.containsReply(raw) &&
    quotedRecords.exists(_.senderId == selfId) &&
    !ReplyExpand.atsOthersNotBot(raw, selfId)
  }

  /**
   * 立刻回分级：
   * - Direct：私聊；正文 `@机器人`；引用机器人发过的消息（未 `@` 他人）；或去空白后角色名在消息首位
   * - NameOnly：句中提角色名、非句首、且没有 `@别人`（可尊裁判 Skip）
   * - None：普通群聊；或 `@别人` 时顺带提名字
   */
  def classifyImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): ImmediateKind =
    classifyImmediateTrigger(event, c, characterName, Nil)

  def classifyImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig,
    characterName: String,
    quotedRecords: Seq[MessageRecord],
  ): ImmediateKind = {
    val isPrivate = event.isInstanceOf[PrivateMessage]
    val msg = Option(event.message).getOrElse("")
    val atBot = ReplyExpand.containsAtBot(msg, event.selfId)
    val atOthers = ReplyExpand.atsOthersNotBot(msg, event.selfId)
    val quoteBot = c.immediateOnQuoteBot && isQuoteBotMessage(msg, event.selfId, quotedRecords)
    val nameAtStart = startsWithCharacterName(msg, characterName)
    val nameHit = mentionsCharacterName(msg, characterName)
    if (c.immediateOnPrivate && isPrivate) ImmediateKind.Direct
    else if (c.immediateOnAt && atBot) ImmediateKind.Direct
    else if (quoteBot) ImmediateKind.Direct
    else if (c.immediateOnAt && nameAtStart) ImmediateKind.Direct
    else if (c.immediateOnAt && nameHit && !atOthers) ImmediateKind.NameOnly
    else ImmediateKind.None
  }


  /**
   * 私聊 / @机器人 / 句首叫名 / 句中提名字（且没 @ 别人）→ 走立刻回通道。
   * 句首叫名与 @机器人 同属 Direct（裁判 Skip 也要应一声）。
   * `@别人` 同时提名字不算点名，改走普通裁判。
   * SXDL 软命中无参考文案时，调用方可用此判断是否回落 LLM 兜底，避免点名静默。
   */
  def isImmediateTrigger(
    event: ChatMessage,
    c: LLMChatConfig = LLMChatConfig.config,
    characterName: String = JamConfig.config.name,
  ): Boolean =
    classifyImmediateTrigger(event, c, characterName) != ImmediateKind.None
}
