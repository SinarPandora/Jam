package o.lartifa.jam.llm

import java.util.concurrent.ConcurrentHashMap

/**
 * 同一话题里 Bot 连续给建议与「方案没被采纳 / 被反驳」信号的轻量追踪。
 * 用于提示词降档与裁判退让，不落库；顺台阶退场、切话题或超时自动清零。
 */
final class TopicStallTracker(
  nowMs: () => Long = () => System.currentTimeMillis(),
  idleClearMs: Long = 10 * 60 * 1000L,
  stallAfterRounds: Int = 2,
) {

  private final case class State(
    topicKey: String,
    topicTokens: Set[String],
    adviceRounds: Int,
    humanRejected: Boolean,
    unrelatedHumanTurns: Int,
    updatedAtMs: Long,
  )

  private val states = new ConcurrentHashMap[String, State]()

  def noteHuman(chatKey: String, text: String, topicKey: String = ""): Unit = {
    val key = Option(chatKey).getOrElse("")
    if (key.isEmpty) return
    val now = nowMs()
    val explicit = normalizeExplicitTopic(topicKey)
    val rejected = looksLikeRejection(text)
    val tokens = extractTokens(text)
    states.compute(key, (_, prev) => {
      if (prev == null || now - prev.updatedAtMs > idleClearMs) {
        State(explicit, tokens, adviceRounds = 0, humanRejected = rejected, unrelatedHumanTurns = 0, now)
      } else if (explicit.nonEmpty && prev.topicKey.nonEmpty && prev.topicKey != explicit) {
        State(explicit, tokens, adviceRounds = 0, humanRejected = rejected, unrelatedHumanTurns = 0, now)
      } else if (rejected) {
        prev.copy(
          topicTokens = prev.topicTokens ++ tokens,
          humanRejected = true,
          unrelatedHumanTurns = 0,
          updatedAtMs = now,
        )
      } else if (prev.adviceRounds > 0 && isClearlyNewTopic(prev.topicTokens, tokens, text)) {
        val nextUnrelated = prev.unrelatedHumanTurns + 1
        if (nextUnrelated >= 2 || hasTopicShiftPhrase(text))
          State(explicit, tokens, adviceRounds = 0, humanRejected = false, unrelatedHumanTurns = 0, now)
        else
          prev.copy(unrelatedHumanTurns = nextUnrelated, updatedAtMs = now)
      } else {
        prev.copy(
          topicTokens = prev.topicTokens ++ tokens,
          unrelatedHumanTurns = 0,
          updatedAtMs = now,
        )
      }
    })
    ()
  }

  def noteBotReply(chatKey: String, text: String, topicKey: String = ""): Unit = {
    val key = Option(chatKey).getOrElse("")
    if (key.isEmpty) return
    val now = nowMs()
    val explicit = normalizeExplicitTopic(topicKey)
    val advice = looksLikeAdvice(text)
    val tokens = extractTokens(text)
    states.compute(key, (_, prev) => {
      val fresh = prev == null || now - prev.updatedAtMs > idleClearMs ||
        (explicit.nonEmpty && prev.topicKey.nonEmpty && prev.topicKey != explicit)
      if (fresh) {
        if (advice)
          State(explicit, tokens, adviceRounds = 1, humanRejected = false, unrelatedHumanTurns = 0, now)
        else
          State(explicit, tokens, adviceRounds = 0, humanRejected = false, unrelatedHumanTurns = 0, now)
      } else if (advice) {
        prev.copy(
          topicKey = if (explicit.nonEmpty) explicit else prev.topicKey,
          topicTokens = prev.topicTokens ++ tokens,
          adviceRounds = prev.adviceRounds + 1,
          unrelatedHumanTurns = 0,
          updatedAtMs = now,
        )
      } else if (isStalled(prev)) {
        // 已经降档且本轮乖乖给了不含建议的情绪/顺台阶回复 → 退场完成，恢复常态
        State(explicit, tokens, adviceRounds = 0, humanRejected = false, unrelatedHumanTurns = 0, now)
      } else {
        prev.copy(updatedAtMs = now)
      }
    })
    ()
  }

  /** 是否应对本轮注入「禁方案转情绪」硬提醒。 */
  def shouldDownshift(chatKey: String): Boolean = {
    val key = Option(chatKey).getOrElse("")
    if (key.isEmpty) false
    else {
      val now = nowMs()
      Option(states.get(key)).exists { s =>
        now - s.updatedAtMs <= idleClearMs && isStalled(s)
      }
    }
  }

  private def isStalled(s: State): Boolean =
    s.adviceRounds >= stallAfterRounds || (s.adviceRounds >= 1 && s.humanRejected)

  def judgeHint(chatKey: String): String =
    if (!shouldDownshift(chatKey)) ""
    else "你已经在这个话题连回过两轮且陷入僵局，没人点名就优先不回。"

  def replyHardHint(chatKey: String): String =
    if (!shouldDownshift(chatKey)) ""
    else
      "你在这个问题上已经连说两次没被采纳。本轮禁止再提任何方案、步骤或讲道理，只给轻松的情绪反应或顺台阶退场。"

  private def normalizeExplicitTopic(topicKey: String): String =
    Option(topicKey).map(_.trim).filter(_.nonEmpty).getOrElse("")

  private def isClearlyNewTopic(prevTokens: Set[String], curTokens: Set[String], text: String): Boolean =
    hasTopicShiftPhrase(text) ||
      (prevTokens.nonEmpty && curTokens.nonEmpty && prevTokens.intersect(curTokens).isEmpty)

  private def hasTopicShiftPhrase(text: String): Boolean = {
    val t = Option(text).getOrElse("")
    TopicShiftHints.exists(t.contains)
  }

  private def extractTokens(text: String): Set[String] = {
    val cleaned = Option(text)
      .getOrElse("")
      .replaceAll("""\[CQ:[^\]]*\]""", " ")
      .replaceAll("""[^\p{IsHan}a-zA-Z0-9]+""", " ")
      .trim
    if (cleaned.isEmpty) Set.empty
    else {
      val out = Set.newBuilder[String]
      cleaned.split("""\s+""").foreach { seg =>
        val s = seg.trim.toLowerCase
        if (s.length >= 2 && !StopWords.contains(s)) {
          if (s.forall(c => c <= 127)) {
            out += s
          } else {
            // 中文按 2-gram 切分，轻量化判断是否有话题词重叠
            var i = 0
            while (i + 2 <= s.length) {
              val g = s.substring(i, i + 2)
              if (!StopWords.contains(g)) out += g
              i += 1
            }
          }
        }
      }
      out.result()
    }
  }

  private[llm] def looksLikeAdvice(text: String): Boolean = {
    val t = Option(text).getOrElse("")
    AdviceHints.exists(t.contains)
  }

  private[llm] def looksLikeRejection(text: String): Boolean = {
    val t = Option(text).getOrElse("")
    RejectHints.exists(t.contains)
  }

  private val AdviceHints = List(
    "你可以",
    "建议",
    "不如",
    "要不",
    "试试",
    "方案",
    "步骤",
    "首先",
    "最好",
    "可以先",
    "先去",
    "可以试",
    "排查",
    "重装",
    "重启",
    "改成",
  )

  private val RejectHints = List(
    "不用",
    "别说了",
    "别提了",
    "不要",
    "不听",
    "算了",
    "闭嘴",
    "吵死",
    "烦死",
    "没问你",
    "不是这个意思",
    "我没说要",
    "已经试过",
    "不行",
    "管不着",
    "别教我",
  )

  private val TopicShiftHints = List(
    "不说这个",
    "换个话题",
    "对了",
    "话说",
    "顺便",
    "今天吃啥",
  )

  private val StopWords = Set(
    "这个",
    "那个",
    "怎么",
    "什么",
    "一下",
    "一个",
    "还是",
    "就是",
    "真的",
    "哈哈",
    "哈哈哈",
    "感觉",
    "觉得",
    "可以",
    "然后",
    "应该",
    "已经",
    "有点",
    "不过",
    "但是",
    "所以",
    "因为",
    "如果",
    "其实",
  )
}

object TopicStallTracker {
  val shared: TopicStallTracker = new TopicStallTracker()
}
