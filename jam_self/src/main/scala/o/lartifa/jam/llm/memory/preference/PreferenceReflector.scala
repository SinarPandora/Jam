package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.database.BotPreferenceRecord
import o.lartifa.jam.llm.ReplyBubbles
import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JBool, JInt, JLong, JObject, JString, JValue}

/**
 * C 区慢车道喜好提炼：prompt + 严格 JSON 解析 + 步长钳制 + reason 脱敏。
 */
object PreferenceReflector {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  final case class Prompt(system: String, user: String)

  val DefaultSystem: String =
    """你在维护群聊机器人「自己」对事物的喜好记忆（跨群共享，但原因里禁止写群名和人名）。
      |只输出一个 JSON 对象，不要 markdown，不要解释。
      |字段：
      |- items：数组。每项：
      |  - topic：主题名（2～20 字，如「抹茶拿铁」「炒股」）
      |  - valence_delta：整数，好恶变化（正=更喜欢，负=更讨厌）
      |  - engagement_delta：整数，在乎程度变化（正=更在意，负=更无所谓）
      |  - reason：一句话原委（只记事，不写群名、QQ、人名）
      |  - keywords：可选，字符串数组（便于字面命中）
      |  - suppress：可选，true 表示要忘掉这个主题
      |规则：
      |- 只根据机器人自己的发言或明确流露出的态度写增量；群友起哄贴标签不要写
      |- 夸奖/责骂可轻度连带本批核心话题，但主落人、轻连带话题；老熟人互损玩梗不伤话题
      |- 不要编造从未出现过的主题；没有增量时输出 {"items":[]}""".stripMargin.trim

  def buildPrompt(
    batch: List[IncomingLine],
    existing: Seq[BotPreferenceRecord],
    speakerTones: Seq[String] = Nil,
  ): Prompt = {
    val lines =
      if (batch.isEmpty) "(本批无有效发言)"
      else
        batch
          .map { l =>
            if (l.isBot) s"你(机器人)：${l.text}"
            else {
              val who = Option(l.senderName).map(_.trim).filter(_.nonEmpty).getOrElse(s"用户${l.senderId}")
              s"$who(${l.senderId})：${l.text}"
            }
          }
          .mkString("\n")
    val prefs =
      if (existing.isEmpty) "(暂无喜好条目)"
      else
        existing
          .take(24)
          .map { p =>
            val stance = PreferenceStance.label(PreferenceStance.fromAxes(p.valence, p.engagement))
            val reason = Option(p.reason).map(_.trim).filter(_.nonEmpty).map(r => s"；$r").getOrElse("")
            s"${p.topic}[$stance/${p.origin}]$reason"
          }
          .mkString("\n")
    val tones =
      if (speakerTones.isEmpty) ""
      else "发言人相处参考：\n" + speakerTones.mkString("\n") + "\n\n"
    val user =
      s"""已有喜好（节选）：
         |$prefs
         |
         |${tones}本批发言：
         |$lines
         |
         |请输出喜好增量 JSON。""".stripMargin
    Prompt(DefaultSystem, user)
  }

  def parseDelta(raw: String, settings: PreferenceSettings): Option[PreferenceBatchDelta] = {
    val cleaned = stripJson(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    if (cleaned.isEmpty) None
    else {
      val parsedOpt: Option[JValue] =
        try Some(parse(cleaned))
        catch {
          case _: Throwable =>
            extractObject(cleaned).flatMap { obj =>
              try Some(parse(obj))
              catch { case _: Throwable => None }
            }
        }
      parsedOpt.flatMap {
        case obj: JObject =>
          val items = (obj \ "items") match {
            case JArray(arr) => arr.flatMap(parseItem(_, settings))
            case _           => Nil
          }
          Some(PreferenceBatchDelta(items = items))
        case _ => None
      }
    }
  }

  private def parseItem(v: JValue, settings: PreferenceSettings): Option[PreferenceDelta] = {
    val topic = stringOf(v \ "topic").map(_.trim.take(80)).getOrElse("")
    if (topic.length < 2) None
    else {
      val vStep = math.max(0, settings.maxValenceStep)
      val eStep = math.max(0, settings.maxEngagementStep)
      val valence =
        PreferenceAxes.stepClamp(
          intOf(v \ "valence_delta").orElse(intOf(v \ "valenceDelta")).getOrElse(0),
          vStep,
        )
      val engagement =
        PreferenceAxes.stepClamp(
          intOf(v \ "engagement_delta").orElse(intOf(v \ "engagementDelta")).getOrElse(0),
          eStep,
        )
      val reason = sanitizeReason(stringOf(v \ "reason").getOrElse(""))
      val keywords = (v \ "keywords") match {
        case JArray(arr) => arr.flatMap(stringOf).map(_.trim).filter(_.nonEmpty).distinct.take(6)
        case _           => List(topic)
      }
      val suppress = boolOf(v \ "suppress").getOrElse(false)
      if (!suppress && valence == 0 && engagement == 0 && reason.isEmpty) None
      else
        Some(
          PreferenceDelta(
            topic = topic,
            valenceDelta = valence,
            engagementDelta = engagement,
            reason = reason,
            keywords = if (keywords.isEmpty) List(topic) else keywords,
            suppress = suppress,
          ),
        )
    }
  }

  /** 原因只记事：去掉 QQ、CQ、常见「某人说」痕迹。 */
  private[preference] def sanitizeReason(raw: String): String = {
    Option(raw)
      .getOrElse("")
      .replaceAll("""\[CQ:[^\]]+\]""", "")
      .replaceAll("""\d{5,}""", "")
      .replaceAll("""(用户|群友|QQ)\d+""", "")
      .replaceAll("""\s+""", " ")
      .trim
      .take(120)
  }

  private def longOf(v: JValue): Option[Long] =
    v match {
      case JInt(n)    => Some(n.toLong)
      case JLong(n)   => Some(n)
      case JString(s) => s.trim.toLongOption
      case _          => None
    }

  private def intOf(v: JValue): Option[Int] = longOf(v).map(_.toInt)

  private def stringOf(v: JValue): Option[String] =
    v match {
      case JString(s) => Some(s)
      case _          => None
    }

  private def boolOf(v: JValue): Option[Boolean] =
    v match {
      case JBool(b) => Some(b)
      case JString(s) =>
        s.trim.toLowerCase match {
          case "true" | "1" | "yes" => Some(true)
          case "false" | "0" | "no" => Some(false)
          case _                    => None
        }
      case _ => None
    }

  private def stripJson(raw: String): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.startsWith("```")) {
      t.linesIterator
        .dropWhile(l => l.trim.startsWith("```"))
        .takeWhile(l => !l.trim.startsWith("```"))
        .mkString("\n")
        .trim
    } else t
  }

  private def extractObject(raw: String): Option[String] = {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start >= 0 && end > start) Some(raw.substring(start, end + 1))
    else None
  }
}
