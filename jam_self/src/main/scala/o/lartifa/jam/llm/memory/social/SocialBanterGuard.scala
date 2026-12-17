package o.lartifa.jam.llm.memory.social

import scala.util.matching.Regex

/**
 * 防止「吐槽机器人能力/逻辑/回复 -> 写入互损口吻/抬杠关系/吐槽印象 -> 更爱顶嘴」正反馈：
 * - 拦截 auto stance 中的互损/抬杠/接吐槽/有来有回/回嘴等引导顶嘴口吻（不误伤 master stance）
 * - 拦截 bot↔人 自动抬杠/互怼关系与针对机器人能力/逻辑/回复的自动负面 impression
 * - 放行对第三人/游戏/工作的吐槽、中性偏好与 merit
 */
object SocialBanterGuard {

  private val CompactWs: Regex = """[\s\u200B-\u200D\uFEFF]+""".r

  private val BlockedStanceTerms: List[String] = List(
    "互损",
    "互怼",
    "抬杠",
    "拌嘴",
    "斗嘴",
    "回嘴",
    "回怼",
    "有来有回",
    "接吐槽",
    "接怼",
  )

  private val CatchTeaseRegex: Regex = """接.{0,4}吐槽""".r
  private val UnnegatedTalkBackRegex: Regex = """(?<![不别勿禁没])顶嘴""".r

  private val BotWordRegex: Regex = """(?i)(?:^|[^a-z])(bot|ai)(?:$|[^a-z])""".r

  private val SelfSheCriticismRegex: Regex =
    """(?:吐槽|挑刺|嫌|嫌弃|嘲讽|抱怨)她(?:的)?(?:能力|逻辑|记忆|记性|回复|功能|反应|智商|算法)""".r

  private val CriticismTerms: List[String] = List(
    "吐槽",
    "挑刺",
    "嫌弃",
    "嫌烦",
    "嫌",
    "抱怨",
    "批评",
    "嘲讽",
    "讥讽",
    "讽刺",
    "喷",
    "骂",
    "质疑",
    "反驳",
    "互损",
    "互怼",
    "抬杠",
    "拌嘴",
    "斗嘴",
    "顶嘴",
    "回嘴",
    "有来有回",
    "没用",
    "无用",
    "难用",
    "不好用",
    "笨",
    "傻",
    "蠢",
    "智障",
    "听不懂",
    "答非所问",
    "胡说",
    "乱说",
    "抽风",
    "发癫",
    "奇怪",
    "不对",
    "太差",
    "很差",
    "很烂",
    "太烂",
    "烦人",
    "好烦",
    "降智",
    "糊涂",
    "记性差",
    "记错",
    "死板",
    "机械",
    "逻辑差",
    "逻辑怪",
    "没逻辑",
    "不通",
  )

  private val DirectBotRelTerms: List[String] = List(
    "挑刺",
    "嫌弃",
    "嘲讽",
    "抱怨",
  )

  private def compact(raw: String): String =
    CompactWs.replaceAllIn(Option(raw).getOrElse(""), "")

  /** auto stance 是否命中互损/抬杠/接吐槽/有来有回/回嘴等引导拌嘴关键词。 */
  def isBlockedAutoStance(stance: String): Boolean = {
    val c = compact(stance)
    if (c.isEmpty) false
    else
      BlockedStanceTerms.exists(c.contains) ||
      CatchTeaseRegex.findFirstIn(c).isDefined ||
      UnnegatedTalkBackRegex.findFirstIn(c).isDefined
  }

  def sanitizeAutoStance(stance: Option[String]): Option[String] =
    stance
      .map(_.trim.take(160))
      .filter(s => s.nonEmpty && !isBlockedAutoStance(s))

  /** 事实是否为对机器人自身能力/逻辑/回复/功能的负面吐槽或挑刺（仅拦截非 master 的 impression/preference）。 */
  def isBotCriticismFact(
    kind: String,
    content: String,
    source: String = SocialKinds.SourceAuto,
    botName: String = "",
  ): Boolean = {
    if (SocialKinds.normalizeSource(source) == SocialKinds.SourceMaster) false
    else {
      val normKind = SocialKinds.normalizeKind(kind)
      if (normKind != SocialKinds.Impression && normKind != SocialKinds.Preference) false
      else {
        val raw = Option(content).getOrElse("").trim
        if (raw.isEmpty) false
        else {
          val c = compact(raw)
          val lower = c.toLowerCase
          val spaced = raw.toLowerCase
          val botNameNorm = compact(botName).toLowerCase
          val mentionsBot =
            c.contains("机器人") ||
              BotWordRegex.findFirstIn(spaced).isDefined ||
              (botNameNorm.length >= 2 && lower.contains(botNameNorm))
          val hasCriticism = CriticismTerms.exists(c.contains)
          (mentionsBot && hasCriticism) || SelfSheCriticismRegex.findFirstIn(c).isDefined
        }
      }
    }
  }

  /** 无 botSelfId 时的关系文本兜底检查（仅拦截明确写「吐槽机器人 / 挑刺bot」的关系，不误伤人类之间关系）。 */
  def isBotCriticismRelationText(relation: String, botName: String = ""): Boolean =
    isBotCriticismFact(SocialKinds.Impression, relation, SocialKinds.SourceAuto, botName)

  /** bot↔人 自动关系边是否属于互损/抬杠/吐槽机器人，放行「一起吐槽第三人」等正当关系。 */
  def isUnsafeBotRelation(
    userA: Long,
    userB: Long,
    relation: String,
    botSelfId: Long,
    source: String = SocialKinds.SourceAuto,
    botName: String = "",
  ): Boolean = {
    if (SocialKinds.normalizeSource(source) == SocialKinds.SourceMaster) false
    else if (botSelfId <= 0L || (userA != botSelfId && userB != botSelfId)) false
    else {
      val c = compact(relation)
      if (c.isEmpty) false
      else if (isBlockedAutoStance(c) || isBotCriticismFact(SocialKinds.Impression, c, source, botName)) true
      else if (DirectBotRelTerms.exists(c.contains)) true
      else c.contains("吐槽") && !c.contains("一起") && !c.contains("陪")
    }
  }
}
