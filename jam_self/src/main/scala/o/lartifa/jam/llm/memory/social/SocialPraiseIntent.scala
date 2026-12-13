package o.lartifa.jam.llm.memory.social

import scala.util.matching.Regex

/**
 * 识别群聊中的「求夸 / 点名夸人 / 问评价」意图，并抽取目标称呼。
 */
object SocialPraiseIntent {

  private val NegativePraise: Regex =
    """(?:别|不要|不用|少|勿|休要)(?:去)?(?:夸|赞|吹|捧|嘴甜)""".r

  private val PraiseSignals: List[Regex] = List(
    """(?:夸夸|夸一下|夸一夸|赞一下|赞一句|夸一句|夸两句|吹一波|捧一句|表扬一下?|夸他|夸她|夸我|夸自己)""".r,
    """(?:夸|赞)\s*(?:\[CQ:at,[^\]]+\]|[^\s，。！？.!?]{1,20})\s*(?:一句|两句|一下)""".r,
    """(?:嘴(?:很|可|挺|超|那么)?甜|会夸人|不会夸人|怎么夸|来夸)""".r,
    """(?:评价|点评)(?:一下)?\s*(?:他|她|我|\[CQ:at,[^\]]+\]|[^\s，。！？,.!?]{1,20})""".r,
    """(?:他|她|\[CQ:at,[^\]]+\]|[^\s，。！？,.!?]{1,20})\s*(?:怎么样|咋样|厉害在哪|强在哪|有什么优点)""".r,
  )

  private val SelfPraiseSignals: Regex =
    """(?:夸夸我|夸一下我|夸一夸我|夸我|夸自己|评价(?:一下)?我|我怎么样|我咋样|我厉害在哪)""".r

  private val TargetFrames: List[Regex] = List(
    """(?:夸夸|夸一下|夸一夸|赞一下|吹一波|捧一句|表扬一下?|评价一下|点评一下|评价|点评)\s*([^\s，。！？,.!?、@]{1,16})""".r,
    """(?:夸|赞)\s*([^\s，。！？,.!?、@]{1,16}?)\s*(?:一句|两句|一下)""".r,
    """(?:(?:你觉得|你认为|你觉得呢|觉得|你说|请问|那你|那)\s*)?([^\s，。！？,.!?、@]{1,16}?)\s*(?:怎么样|咋样|厉害在哪|强在哪|有什么优点)""".r,
  )

  private val NonPersonTargets: Set[String] = Set(
    "我", "他", "她", "它", "你", "自己", "大家", "别人", "人家",
    "人", "群友", "个人", "一句", "两句", "一下", "一点", "这个", "那个",
    "今天", "现在", "刚才", "到底", "真的", "是不是",
  )

  /** 判断本句是否在要求机器人夸人或对某人作出评价。 */
  def isPraiseRequest(text: String): Boolean = {
    val src = Option(text).map(_.trim).getOrElse("")
    if (src.isEmpty) false
    else if (NegativePraise.findFirstIn(src).isDefined) false
    else PraiseSignals.exists(_.findFirstIn(src).isDefined)
  }

  /** 判断本句是否在求夸说话人自己。 */
  def isSelfPraise(text: String): Boolean = {
    val src = Option(text).map(_.trim).getOrElse("")
    src.nonEmpty && !NegativePraise.findFirstIn(src).isDefined && SelfPraiseSignals.findFirstIn(src).isDefined
  }

  /** 从求夸 / 问评价句式里抽出可能的外号或称呼，供精确匹配入座。 */
  def extractPraiseTargets(text: String): List[String] = {
    val src = Option(text).map(_.trim).getOrElse("")
    if (src.isEmpty || NegativePraise.findFirstIn(src).isDefined) Nil
    else
      TargetFrames
        .flatMap(_.findAllMatchIn(src).flatMap(m => cleanTarget(m.group(1))))
        .distinct
  }

  private def cleanTarget(raw: String): Option[String] = {
    val stripped =
      Option(raw)
        .map(_.trim)
        .getOrElse("")
        .replaceAll("""^[「『"“'@]+""", "")
        .replaceAll("""^(?:你觉得|你认为|觉得|你说|请问|那你)""", "")
        .replaceAll("""[」』"”'的啊呀呢吗吧么啦嘛]+$""", "")
        .replaceAll("""(?:一句|两句|一下)$""", "")
        .trim
    if (stripped.isEmpty || stripped.length > 16) None
    else if (NonPersonTargets.contains(stripped)) None
    else Some(stripped)
  }
}
