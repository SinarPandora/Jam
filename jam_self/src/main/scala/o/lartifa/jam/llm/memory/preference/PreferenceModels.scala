package o.lartifa.jam.llm.memory.preference

import o.lartifa.jam.database.BotPreferenceRecord
import o.lartifa.jam.llm.memory.social.SocialAliasCodec

/** topic_card.preference 配置（安全默认值）。 */
final case class PreferenceSettings(
  enabled: Boolean = true,
  maxLearned: Int = 36,
  maxValenceStep: Int = 12,
  maxEngagementStep: Int = 10,
  minSemanticScore: Double = 0.55,
  decayIdleDays: Int = 21,
  suppressTtlDays: Int = 60,
  maxPromptChars: Int = 180,
)

sealed trait PreferenceStance

object PreferenceStance {
  case object Love extends PreferenceStance
  case object Curious extends PreferenceStance
  case object Dislike extends PreferenceStance
  case object Bored extends PreferenceStance

  def fromAxes(valence: Int, engagement: Int): PreferenceStance = {
    val v = math.max(-100, math.min(100, valence))
    val e = math.max(0, math.min(100, engagement))
    if (v >= 35) Love
    else if (v >= 10 && e >= 25) Curious
    else if (v <= -16 && e >= 35) Dislike
    else Bored
  }

  def label(stance: PreferenceStance): String =
    stance match {
      case Love    => "喜欢"
      case Curious => "好奇"
      case Dislike => "讨厌"
      case Bored   => "无感"
    }

  def judgeLine(topic: String, stance: PreferenceStance): String = {
    val t = Option(topic).map(_.trim).filter(_.nonEmpty).getOrElse("这个")
    stance match {
      case Love    => s"你平时很喜欢「$t」，看到大家聊这个会更有兴致接话。"
      case Curious => s"你对「$t」有点好奇，话头合适可以搭一句。"
      case Dislike => s"你很讨厌「$t」，有人提这个你可能会吐槽或嫌弃两句。"
      case Bored   => s"你对「$t」没什么兴趣，没叫到你的话大概率懒得接。"
    }
  }
}

object PreferenceOrigins {
  val Innate: String = "innate"
  val Master: String = "master"
  val Learned: String = "learned"
  val StatusActive: String = "active"
  val StatusSuppressed: String = "suppressed"

  def normalizeOrigin(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case Innate | "先天" | "人设"       => Innate
      case Master | "主人" | "手动"       => Master
      case _                              => Learned
    }

  def isLocked(origin: String): Boolean = {
    val o = normalizeOrigin(origin)
    o == Innate || o == Master
  }
}

final case class PreferenceDelta(
  topic: String,
  valenceDelta: Int = 0,
  engagementDelta: Int = 0,
  reason: String = "",
  keywords: List[String] = Nil,
  suppress: Boolean = false,
)

final case class PreferenceBatchDelta(
  items: List[PreferenceDelta] = Nil,
)

final case class PreferenceMatch(
  record: BotPreferenceRecord,
  score: Double,
  byKeyword: Boolean,
) {
  def stance: PreferenceStance =
    PreferenceStance.fromAxes(record.valence, record.engagement)
}

object PreferenceTopicKey {
  def of(topic: String): String =
    Option(topic)
      .map(_.trim.toLowerCase)
      .getOrElse("")
      .replaceAll("\\s+", "")
      .take(80)

  def encodeKeywords(words: Iterable[String]): String =
    SocialAliasCodec.encode(words)

  def decodeKeywords(raw: String): List[String] =
    SocialAliasCodec.decode(raw)
}

object PreferenceAxes {
  def clampValence(v: Int): Int = math.max(-100, math.min(100, v))
  def clampEngagement(e: Int): Int = math.max(0, math.min(100, e))

  def stepClamp(delta: Int, maxStep: Int): Int = {
    val step = math.max(0, maxStep)
    math.max(-step, math.min(step, delta))
  }

  /** 主人命令四态 → 初始轴值 */
  def seedForLabel(label: String): (Int, Int) =
    Option(label).map(_.trim).getOrElse("") match {
      case "喜欢" | "love" | "热衷"       => (70, 70)
      case "好奇" | "curious" | "种草"   => (22, 45)
      case "讨厌" | "dislike" | "雷点"   => (-70, 70)
      case "无感" | "bored" | "没兴趣"  => (0, 15)
      case _                             => (0, 30)
    }
}
