package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.LoggedFallback.*
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.onebot.cq.ReplyExpand
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage}
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * 群复读可跟一句：≥2 不同人类连续同文时，单独问模型「跟 / 不跟」；
 * 跟则原样旁路发出（不经闲聊生成、不经接话裁判）。
 */
object GroupEchoFollow {

  sealed trait Verdict
  object Verdict {
    case object Follow extends Verdict
    case object Skip extends Verdict
  }

  /** 硬过滤通过后的同文串。 */
  final case class Hit(
    text: String,
    humanSenderIds: Set[Long],
  )

  val DefaultPrompt: String =
    """你在决定要不要跟着群友复读同一句话。把自己当成群里的真人。
      |只输出一个词：跟 或 不跟。
      |跟：大家在闹、复读本身就是玩梗，你插一句同文很自然。
      |不跟：内容尴尬、敏感、像起哄伤人、你刚跟过、或这时插嘴会破坏气氛。
      |不要解释。不要输出别的字。
      |""".stripMargin.trim

  private val CqTag = """\[CQ:[^\]]*\]""".r
  private val AtAllMarker = "@全体"

  /**
   * 从最近记录（最新在前）认出当前同文串。
   * @return `(hit, botAlreadyInStreak)`；人数不够为 None。
   */
  def detect(
    historyNewestFirst: Seq[MessageRecord],
    currentText: String,
    selfId: Long,
    minHumans: Int = 2,
  ): Option[(Hit, Boolean)] = {
    val text = Option(currentText).getOrElse("")
    if (text.isEmpty || minHumans < 2) None
    else {
      val usable = ChatPromptBuilder.forPrompt(historyNewestFirst)
      val streak = usable.takeWhile(r => Option(r.message).getOrElse("") == text)
      if (streak.isEmpty) None
      else {
        val humans =
          streak.iterator
            .map(_.senderId)
            .filter(id => id != selfId)
            .toSet
        if (humans.size < minHumans) None
        else {
          val botAlready = selfId > 0 && streak.exists(r => r.senderId == selfId)
          Some(Hit(text, humans) -> botAlready)
        }
      }
    }
  }

  /**
   * 内容硬过滤：偏短纯文本；含 CQ、@全体、换行等不够格。
   * 只判定是否够格问模型；通过后仍按原文发送。
   */
  def passesHardFilter(text: String, maxChars: Int): Boolean = {
    val raw = Option(text).getOrElse("")
    val trimmed = raw.trim
    if (trimmed.isEmpty) false
    else if (maxChars > 0 && trimmed.length > maxChars) false
    else if (CqTag.findFirstIn(raw).nonEmpty) false
    else if (raw.contains(AtAllMarker) || raw.toLowerCase.contains("atall")) false
    else if (raw.exists(ch => ch == '\n' || ch == '\r')) false
    else true
  }

  def parse(raw: String): Option[Verdict] = {
    val t = Option(raw).map(_.replaceAll("\\s+", "")).getOrElse("")
    if (t.isEmpty) None
    else if (t.contains("不跟") || t.contains("不复") || t.contains("别跟")) Some(Verdict.Skip)
    else if (t.contains("跟") || t.contains("复读")) Some(Verdict.Follow)
    else None
  }

  def buildUser(
    historyLines: Seq[String],
    current: String,
    speaker: String = "对方",
    humanCount: Int = 2,
    clockHint: String = ClockHint.line(),
  ): String = {
    val hist =
      if (historyLines.isEmpty) "(暂无更早的聊天)"
      else historyLines.mkString("\n")
    val who = Option(speaker).map(_.trim).filter(_.nonEmpty).getOrElse("对方")
    val said = Option(current).getOrElse("")
    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    s"""最近的聊天（每行都是「谁：说了什么」）：
       |$hist
       |
       |$who：$said
       |刚才至少 $humanCount 个不同的人连续发了同一句。$when
       |只输出：跟 或 不跟""".stripMargin
  }

  def decide(
    event: ChatMessage,
    hit: Hit,
    excludeMessageIds: Set[Long] = Set.empty,
    client: OpenAiChatClient = OpenAiChatClient.shared,
    cfg: () => LLMChatConfig = () => LLMChatConfig.config,
    preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] =
      ids => ChatFallbackService.preferredNamesByQQ(ids),
    lookupMessageById: Long => Task[Option[MessageRecord]] =
      ChatFallbackSupport.defaultLookupMessage,
    recentHistoryLookup: (ChatMessage, Int) => Task[Seq[MessageRecord]] =
      (e, n) => JamContext.messagePool.lasts(e, n, 1),
    characterName: () => String = () => scala.util.Try(JamConfig.config.name).getOrElse(""),
  ): Task[Verdict] = {
    val c = cfg()
    val system =
      Option(c.echoFollowPrompt).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultPrompt)
    val drop = excludeMessageIds + event.messageId
    recentHistoryLookup(event, 8)
      .orLogDefault("群复读读取近期消息失败", Seq.empty)
      .flatMap { history =>
        val usable =
          ChatPromptBuilder.forPrompt(history.filterNot(record => drop.contains(record.messageId)))
        ChatFallbackSupport
          .expandHistoryWithPreferred(
            records = usable,
            selfId = event.selfId,
            characterName = characterName(),
            extraNameIds = List(event.senderId),
            extraTexts = List(hit.text),
            preferredNamesLookup = preferredNamesLookup,
            lookupMessageById = lookupMessageById,
          )
          .flatMap { case (expandedUsable, preferred, nameOf, _) =>
            val shownCurrent = ReplyExpand.expandMentions(hit.text, nameOf)
            val lines = expandedUsable.reverseIterator
              .map(r => ChatPromptBuilder.formatRecord(r, event.selfId, preferredNamesByQQ = preferred))
              .toList
            val user = buildUser(
              lines,
              shownCurrent,
              speaker = ChatPromptBuilder.speakerOf(event, event.selfId, preferred.getOrElse(event.senderId, "")),
              humanCount = hit.humanSenderIds.size,
            )
            client
              .completeAs("echo", system, user, maxTokensOverride = Some(8), webSearch = false)
              .map(raw => parse(raw).getOrElse(Verdict.Skip))
              .orLogDefault("群复读判决调用失败", Verdict.Skip)
          }
      }
  }

  /**
   * 仅群聊且开关打开时尝试认同文串。
   * - [[None]]：不是跟读路径，回落普通接话裁判
   * - [[Some(Left)]]：同文串已成形但应静默（硬过滤未过 / 本串已跟过），不回落闲聊
   * - [[Some(Right)]]：够格，可问跟/不跟
   */
  def classify(
    event: ChatMessage,
    historyNewestFirst: Seq[MessageRecord],
    currentText: String,
    c: LLMChatConfig,
  ): Option[Either[Unit, Hit]] = {
    if (!c.echoFollowEnabled) None
    else if (!event.isInstanceOf[GroupMessage]) None
    else {
      val text = Option(currentText).getOrElse("")
      detect(
        historyNewestFirst,
        text,
        selfId = event.selfId,
        minHumans = c.echoFollowMinHumans,
      ) match {
        case None => None
        case Some((_, true)) =>
          Some(Left(()))
        case Some((hit, false)) =>
          if (passesHardFilter(hit.text, c.echoFollowMaxChars)) Some(Right(hit))
          else Some(Left(()))
      }
    }
  }
}
