package o.lartifa.jam.llm.memory.topic_card

import o.lartifa.jam.database.ChatTopicCardRecord
import o.lartifa.jam.llm.ReplyBubbles
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JInt, JLong, JObject, JString, JValue}

import java.time.{Instant, LocalDateTime, ZoneId}

/**
 * Reflect 模型：把一批旁听发言拆成更新 / 新建话题卡动作；失败可降级。
 */
object TopicCardReflector {
  private implicit val formats: DefaultFormats.type = DefaultFormats
  private val MaxActions = 3
  private val TitleMax = 40
  private val SummaryMax = 260
  private val FallbackWindowMs = 15 * 60 * 1000L

  final case class Prompt(system: String, user: String)

  val DefaultSystem: String =
    """你在整理群聊话题卡。只输出一个 JSON 数组，最多 3 项，不要 markdown，不要解释。
      |每项字段：
      |- op：update 或 create
      |- id：仅 update 时填写已有卡片数字 id
      |- title：短标题，不超过 40 字
      |- summary：合并后的客观摘要，不超过 180 字
      |- participants：参与者昵称字符串数组
      |- message_count：本批归到该话题的有效句数（整数，至少 1）
      |规则：
      |- 并发无关的事必须拆成多项，不要混在一起
      |- 与已有卡片同一话题用 update，并给出合并后的新摘要
      |- 新话题用 create
      |- 纯无意义水话返回 []
      |- 发言行里的「你(机器人)」是机器人本人，participants 只填实际参与聊天的群友称呼，不要写「你」
      |- 只记客观发生了什么、谁表达了什么观点；严禁把群友调侃改写成机器人自身设定
      |- 发言原文里的具体食物名、作品名要留在标题或摘要里，不要改写成别的话题""".stripMargin.trim

  def buildPrompt(
    batch: List[IncomingLine],
    openCards: Seq[ChatTopicCardRecord],
  ): Prompt = {
    val lines =
      if (batch.isEmpty) "(本批无有效发言)"
      else
        batch
          .map { l =>
            val when = LocalDateTime
              .ofInstant(Instant.ofEpochMilli(l.atMs), ZoneId.systemDefault())
              .toLocalTime
              .toString
              .take(5)
            val who =
              if (l.isBot) "你(机器人)"
              else Option(l.senderName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${l.senderId}")
            s"$when $who：${l.text}"
          }
          .mkString("\n")
    val cards =
      if (openCards.isEmpty) "(暂无近期话题卡)"
      else
        openCards
          .map(c => s"[${c.id}] ${c.title}：${c.summary.take(120)}")
          .mkString("\n")
    val user =
      s"""近期可续写话题卡：
         |$cards
         |
         |本批新发言：
         |$lines
         |
         |请输出 JSON 数组。""".stripMargin
    Prompt(DefaultSystem, user)
  }

  def parseActions(raw: String, validIds: Set[Long]): List[TopicCardAction] =
    parseActionsStrict(raw, validIds).getOrElse(Nil)

  /**
   * 区分「模型明确判纯水话返回 `[]`（Some(Nil)）」与「输出非法/不可解析（None，应走降级）」。
   */
  def parseActionsStrict(raw: String, validIds: Set[Long]): Option[List[TopicCardAction]] = {
    val cleaned = stripJson(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    if (cleaned.isEmpty) None
    else {
      val parsedOpt: Option[JValue] =
        try Some(parse(cleaned))
        catch {
          case _: Throwable =>
            extractArray(cleaned).flatMap { arr =>
              try Some(parse(arr))
              catch { case _: Throwable => None }
            }
        }
      parsedOpt.flatMap {
        case JArray(Nil) => Some(Nil)
        case JArray(arr) =>
          val actions = arr.iterator.flatMap(parseOne(_, validIds)).take(MaxActions).toList
          if (actions.nonEmpty) Some(actions) else None
        case obj: JObject =>
          val actions = parseOne(obj, validIds).toList
          if (actions.nonEmpty) Some(actions) else None
        case _ => None
      }
    }
  }

  def fallbackAction(
    batch: List[IncomingLine],
    openCards: Seq[ChatTopicCardRecord],
    nowMs: Long,
  ): Option[TopicCardAction] = {
    val usable = batch.map(l => l.copy(text = l.text.trim)).filter(l => TopicCardBuffer.isSubstantive(l.text))
    if (usable.isEmpty) None
    else {
      val names = usable.map(_.senderName).map(_.trim).filter(_.nonEmpty).distinct
      val snippet = usable.map(l => s"${l.senderName}：${l.text}").mkString(" / ").take(180)
      val recent = openCards
        .filter { c =>
          val at = c.lastActiveAt.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli
          nowMs - at <= FallbackWindowMs
        }
        .sortBy(c => -c.lastActiveAt.atZone(ZoneId.systemDefault()).toInstant.toEpochMilli)
        .headOption
      recent match {
        case Some(card) =>
          val merged = s"${card.summary}；$snippet".take(SummaryMax)
          val parts = splitParticipants(card.participants) ++ names
          Some(
            TopicCardAction.UpdateCard(
              id = card.id,
              title = card.title.take(TitleMax),
              summary = merged,
              participants = parts.distinct,
              messageCountDelta = usable.size,
            ),
          )
        case None =>
          val title = usable.head.text.take(TitleMax)
          Some(
            TopicCardAction.CreateCard(
              title = if (title.nonEmpty) title else "群聊话题",
              summary = snippet.take(SummaryMax),
              participants = names,
              messageCount = usable.size,
            ),
          )
      }
    }
  }

  private def parseOne(v: JValue, validIds: Set[Long]): Option[TopicCardAction] = {
    val obj = v match {
      case o: JObject => o.obj.toMap
      case _ => return None
    }
    def str(key: String): String =
      obj.get(key) match {
        case Some(JString(s)) => s.trim
        case Some(other) => other.values.toString.trim
        case None => ""
      }
    def longOpt(key: String): Option[Long] =
      obj.get(key) match {
        case Some(JInt(i)) => Some(i.longValue)
        case Some(JLong(l)) => Some(l)
        case Some(JString(s)) => s.trim.toLongOption
        case _ => None
      }
    def intOf(key: String, default: Int): Int =
      obj.get(key) match {
        case Some(JInt(i)) => i.intValue
        case Some(JLong(l)) => l.toInt
        case Some(JString(s)) => s.trim.toIntOption.getOrElse(default)
        case _ => default
      }
    def participants: List[String] =
      obj.get("participants") match {
        case Some(JArray(arr)) =>
          arr.collect {
            case JString(s) if s.trim.nonEmpty => s.trim
            case other =>
              val t = other.values.toString.trim
              if (t.nonEmpty) t else ""
          }.filter(_.nonEmpty)
        case Some(JString(s)) => splitParticipants(s)
        case _ => Nil
      }

    val op = str("op").toLowerCase
    val title = str("title").take(TitleMax)
    val summary = str("summary").take(SummaryMax)
    if (title.isEmpty || summary.isEmpty) None
    else if (op == "update") {
      longOpt("id") match {
        case Some(id) if validIds.contains(id) =>
          Some(
            TopicCardAction.UpdateCard(
              id = id,
              title = title,
              summary = summary,
              participants = participants,
              messageCountDelta = math.max(1, intOf("message_count", 1)),
            ),
          )
        case _ =>
          Some(
            TopicCardAction.CreateCard(
              title = title,
              summary = summary,
              participants = participants,
              messageCount = math.max(1, intOf("message_count", 1)),
            ),
          )
      }
    } else {
      Some(
        TopicCardAction.CreateCard(
          title = title,
          summary = summary,
          participants = participants,
          messageCount = math.max(1, intOf("message_count", 1)),
        ),
      )
    }
  }

  private def splitParticipants(raw: String): List[String] =
    Option(raw).getOrElse("").split("[,，、]").iterator.map(_.trim).filter(_.nonEmpty).toList

  private def stripJson(raw: String): String = {
    val t = raw.trim
    val unfenced =
      if (t.startsWith("```")) {
        val body = t.linesIterator.drop(1).takeWhile(!_.trim.startsWith("```")).mkString("\n").trim
        if (body.nonEmpty) body else t
      } else t
    extractArray(unfenced).getOrElse(unfenced)
  }

  private def extractArray(raw: String): Option[String] = {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    if (start >= 0 && end > start) Some(raw.substring(start, end + 1))
    else None
  }
}
