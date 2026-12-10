package o.lartifa.jam.llm

/**
 * 最小黑话自学习：从一句短定义里抽出「词 → 释义」。
 * 只认单行、短词，避免误学长句。
 */
object JargonAutoLearn {

  private val CqPattern = """\[CQ:[^\]]*\]""".r

  private val Pattern =
    """^\s*(.{1,20}?)\s*(就是|是指|＝|=)\s*(.{1,40}?)\s*$""".r

  final case class Learned(term: String, meaning: String)

  private val ForbiddenTermChars = Set('[', ']', '：', ':', '，', ',', '。', '！', '!', '？', '?', '；', ';', '"', '“', '”', '「', '」')
  private val DanglingOpenBrackets = Set('（', '(', '【', '[')
  private val MultiClauseSeparators = Set('，', ',', '。', '；', ';')

  // 「就是」在口语里极常作系动词/副词（「这就是…」「我觉得就是…」「…其实就是…」），把明显非词条前缀挡掉
  private val StopTerms = Set(
    "这", "那", "我", "你", "他", "她", "它", "咱", "咱们", "我们", "你们", "他们", "她们",
    "就", "也", "都", "才", "只", "还", "真", "很", "太", "挺", "好", "人", "事",
    "大家", "别人", "人家", "其实", "反正", "不过", "但是", "所以", "而且", "然后", "因为",
    "虽然", "如果", "只要", "主要", "估计", "应该", "可能", "大概", "好像", "感觉", "觉得",
    "我觉得", "你觉得", "我感觉", "我以为", "我记得", "我认为", "本来", "原来", "以前", "之前",
    "现在", "刚才", "最近", "一般", "通常", "基本", "确实", "真的", "真是",
  )

  private val ConversationalPrefixes = List(
    "我觉得", "我感觉", "我以为", "我记得", "我认为", "我的", "你的", "他的", "她的",
    "这个", "那个", "这种", "那种", "这些", "那些", "其实", "反正", "那最",
    "如果", "要是", "虽然", "因为", "所以", "只要", "除非", "别人", "没有", "然后",
    "我这边", "你那边", "工作", "不利于",
  )

  private val ConversationalSuffixes = List(
    "其实", "反正", "本来", "主要", "应该", "可能", "大概", "好像", "感觉", "觉得",
    "我", "你", "他", "她", "它", "也", "不",
  )

  private val EmotionalEndings = Set('！', '!', '？', '?', '～', '~')

  private def isConversationalFragment(term: String, op: String, meaning: String): Boolean = {
    val lower = term.toLowerCase
    val singleAscii = term.length == 1 && term.head <= 127
    val tooLong = op == "就是" && term.length > 8
    val hasMentionOrSpaceOnJiuShi =
      term.contains('@') || (op == "就是" && term.exists(_.isWhitespace))
    val stopHit = StopTerms.contains(lower) ||
      ConversationalPrefixes.exists(term.startsWith) ||
      ConversationalSuffixes.exists(term.endsWith) ||
      (term.length >= 4 && term.endsWith("的"))
    val brokenMeaning =
      meaning.lastOption.exists(DanglingOpenBrackets.contains) ||
        meaning.lastOption.exists(EmotionalEndings.contains) ||
        meaning.contains("【】") ||
        meaning.contains("（）") ||
        meaning.contains("()") ||
        (op == "就是" && meaning.exists(MultiClauseSeparators.contains))
    singleAscii || tooLong || hasMentionOrSpaceOnJiuShi || stopHit || brokenMeaning
  }

  def extract(text: String): Option[Learned] = {
    val clean = CqPattern.replaceAllIn(Option(text).getOrElse(""), " ").replaceAll("""\s+""", " ").trim
    if (clean.isEmpty || clean.contains('\n') || clean.length > 80) None
    else
      clean match {
        case Pattern(term, op, meaning) =>
          val t = term.trim
          val m = meaning.trim
          if (
            t.isEmpty || m.isEmpty || t == m ||
            t.exists(ForbiddenTermChars.contains) ||
            isConversationalFragment(t, op, m)
          ) None
          else Some(Learned(t, m))
        case _ => None
      }
  }
}
