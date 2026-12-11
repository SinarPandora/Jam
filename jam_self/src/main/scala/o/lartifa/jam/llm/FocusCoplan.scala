package o.lartifa.jam.llm

import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.database.MessageRecord
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{JArray, JObject, JString, JValue}
import zio.{Task, ZIO}

/**
 * Focus 真共规划（B2）：组内合并近况 → 一次决策 → 按会话投递。
 * 自写薄实现，不移植 Maisaka Planner。
 */
object FocusCoplan {

  final case class Action(to: ChatInfo, say: String)

  def buildPrompt(
    persona: String,
    members: List[ChatInfo],
    memberContext: String,
    trigger: ChatInfo,
    triggerText: String,
    triggerSpeaker: String = "",
    clockHint: String = ClockHint.line(),
  ): ChatPromptBuilder.BuiltPrompt = {
    val memberList = members.map(_.serialize).mkString(", ")
    val who = Option(triggerSpeaker).map(_.trim).filter(_.nonEmpty).getOrElse("对方")
    val system =
      s"""$persona
         |
         |你同时照看一组关联会话，需要做一次统一规划：决定分别在哪些会话开口、说什么；不需要开口的会话就沉默。
         |
         |规则：
         |- 只输出一个 JSON 数组，不要 markdown，不要解释
         |- 数组元素形如 {"to":"会话键","say":"要说的话"}；沉默时 say 用空字符串
         |- 会话键必须是下列之一：$memberList
         |- 每句口语、短；一次只接一个话题
         |- 分清谁说了什么，人称只对准当前说话人
         |- 触发会话是 ${trigger.serialize}，$who 说：「${clip(triggerText, 160)}」——优先考虑要不要在这里接话
         |""".stripMargin.trim
    val when = Option(clockHint).map(_.trim).filter(_.nonEmpty).map(s => s"\n$s").getOrElse("")
    val user =
      s"""关联会话近况：
         |${if (memberContext.isBlank) "(暂无)" else memberContext}$when
         |
         |请输出规划 JSON：""".stripMargin
    ChatPromptBuilder.BuiltPrompt(system = system, user = user)
  }

  /**
   * 解析模型输出。优先 JSON 数组；失败则整段当作触发会话的一句回复。
   */
  def parsePlan(raw: String, members: List[ChatInfo], trigger: ChatInfo): List[Action] = {
    val allowed = members.map(_.serialize).toSet
    val trimmed = Option(raw).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) Nil
    else {
      val fromJson = parseJsonActions(trimmed, allowed)
      if (fromJson.nonEmpty) fromJson
      else {
        val say = sanitizeSay(stripCodeFence(trimmed))
        if (say.isEmpty) Nil else List(Action(trigger, say))
      }
    }
  }

  def gatherMemberContext(
    members: List[ChatInfo],
    perChatLimit: Int,
    botSelfId: Long = 0L,
    preferredNamesLookup: Iterable[Long] => Task[Map[Long, String]] =
      ids => ChatFallbackService.preferredNamesByQQ(ids),
    lookupMessageById: Long => Task[Option[MessageRecord]] =
      ChatFallbackSupport.defaultLookupMessage,
    memberHistoryLookup: (ChatInfo, Int) => Task[Seq[MessageRecord]] =
      (member, limit) => JamContext.messagePool.lastsForChat(member, limit, 1),
    characterName: () => String = () => scala.util.Try(JamConfig.config.name).getOrElse(""),
  ): Task[String] = {
    if (members.isEmpty || perChatLimit <= 0) ZIO.succeed("")
    else {
      val fetchLimit = math.min(80, perChatLimit * 2 + 4)
      ZIO
        .foreach(members)(member => memberHistoryLookup(member, fetchLimit).map(member -> _))
        .flatMap { fetched =>
          val perMember = fetched.map { case (member, rows) =>
            member -> ChatPromptBuilder.forPrompt(rows).take(perChatLimit).reverse
          }
          val allRows = perMember.flatMap(_._2)
          if (allRows.isEmpty) ZIO.succeed("")
          else {
            val effectiveSelfId =
              if (botSelfId > 0L) botSelfId
              else allRows.iterator.map(_.selfId).find(_ > 0L).getOrElse(0L)
            ChatFallbackSupport
              .expandHistoryWithPreferred(
                records = allRows,
                selfId = effectiveSelfId,
                characterName = characterName(),
                preferredNamesLookup = preferredNamesLookup,
                lookupMessageById = lookupMessageById,
              )
              .map { case (expandedAll, preferred, _, _) =>
                var offset = 0
                perMember
                  .flatMap { case (member, rows) =>
                    val slice = expandedAll.slice(offset, offset + rows.size)
                    offset += rows.size
                    val lines = slice.iterator
                      .map { r =>
                        val rowSelfId = if (effectiveSelfId > 0L) effectiveSelfId else r.selfId
                        ChatPromptBuilder.formatRecord(r, rowSelfId, redactImages = true, preferredNamesByQQ = preferred)
                      }
                      .mkString("\n")
                    if (lines.isEmpty) None
                    else Some(s"[${member.serialize}]\n$lines")
                  }
                  .mkString("\n\n")
              }
          }
        }
    }
  }

  def deliver(
    actions: List[Action],
    triggerEvent: ChatMessage,
  ): Task[Unit] =
    ZIO
      .foreachDiscard(actions) { action =>
        val text = sanitizeSay(action.say)
        if (text.isEmpty) ZIO.unit
        else {
          val send =
            if (action.to == ChatInfo(triggerEvent))
              ZIO.attempt(triggerEvent.respond(text)).unit
            else
              ZIO.attempt(action.to.sendMsg(text)).unit
          send *>
            (if (action.to == ChatInfo(triggerEvent))
               JamContext.messagePool.recordAPlaceholder(triggerEvent, "Focus共规划").unit
             else ZIO.unit)
        }
      }

  private def parseJsonActions(raw: String, allowed: Set[String]): List[Action] = {
    val candidate = extractJsonArray(stripCodeFence(raw))
    try {
      parse(candidate) match {
        case JArray(items) =>
          items.flatMap {
            case obj: JObject =>
              val to = stringField(obj, "to").orElse(stringField(obj, "chat"))
              val say = stringField(obj, "say").orElse(stringField(obj, "reply")).getOrElse("")
              to.filter(allowed.contains).flatMap { key =>
                ChatInfo.parseKey(key).map(chat => Action(chat, sanitizeSay(say)))
              }
            case _ => None
          }
        case _ => Nil
      }
    } catch {
      case _: Exception => Nil
    }
  }

  private def stringField(obj: JObject, name: String): Option[String] =
    (obj \ name) match {
      case JString(s) => Some(s.trim)
      case _          => None
    }

  private def extractJsonArray(raw: String): String = {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
  }

  private def stripCodeFence(raw: String): String = {
    val t = raw.trim
    if (t.startsWith("```")) {
      t.linesIterator
        .drop(1)
        .takeWhile(line => !line.trim.startsWith("```"))
        .mkString("\n")
        .trim
    } else t
  }

  private def sanitizeSay(raw: String): String =
    Option(raw)
      .map(_.trim)
      .filterNot(s => s.isEmpty || s.equalsIgnoreCase("skip") || s.equalsIgnoreCase("silence"))
      .map { s =>
        s.linesIterator.map(_.trim).filter(_.nonEmpty).take(4).mkString("\n").take(500)
      }
      .getOrElse("")

  private def clip(text: String, n: Int): String = {
    val t = text.replace('\n', ' ').trim
    if (t.length > n) t.take(n) + "…" else t
  }
}
