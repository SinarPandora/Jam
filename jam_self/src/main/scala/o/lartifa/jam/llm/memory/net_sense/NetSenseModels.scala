package o.lartifa.jam.llm.memory.net_sense

import o.lartifa.jam.llm.memory.social.SocialAliasCodec

/** topic_card.net_sense 配置（安全默认值）。 */
final case class NetSenseSettings(
  enabled: Boolean = true,
  maxPromptTerms: Int = 6,
  maxPromptChars: Int = 360,
  taughtConfidence: Int = 3,
  nightlyConfidence: Int = 2,
  legacyConfidence: Int = 3,
  manualConfidence: Int = 4,
  nightlyCardLimit: Int = 20,
  nightlyMessageLimit: Int = 120,
  nightlyMinRepeat: Int = 2,
  /** 主人删词条后抑制自动写回的天数 */
  suppressTtlDays: Int = 30,
  /** 长段自然语言命中教梗信号词时，是否异步调一次 reflect 抽词 */
  fastReflectEnabled: Boolean = true,
  fastNeighborLimit: Int = 3,
  fastNeighborWindowMs: Long = 90_000L,
  /** 追加的教梗信号词（会与默认信号词合并） */
  fastReflectSignals: List[String] = Nil,
  /** 长期未命中且低可信度的自动词条清理天数 */
  staleIdleDays: Int = 30,
  /** 允许按 staleIdleDays 自动清理的最高可信度（仅清非 manual/legacy） */
  staleMaxConfidence: Int = 2,
)

/** 释义是否值得入库 / 注入近景。 */
object NetSenseMeaning {
  val PendingPlaceholder: String = "群里反复提到，释义待补"

  def isUsable(meaning: String): Boolean = {
    val m = Option(meaning).map(_.trim).getOrElse("")
    m.nonEmpty && m != PendingPlaceholder && !m.contains("释义待补")
  }
}

object NetSenseSources {
  val TaughtByUser: String = "taught_by_user"
  val NightlyExtract: String = "nightly_extract"
  val Manual: String = "manual"
  val Legacy: String = "legacy"
  val WebSearch: String = "web_search"

  def normalize(raw: String): String =
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case TaughtByUser | "taught" | "群友" | "群友教的" => TaughtByUser
      case NightlyExtract | "nightly" | "夜间" | "提炼"  => NightlyExtract
      case Legacy | "遗留" | "旧表"                       => Legacy
      case WebSearch | "search" | "联网" | "搜索"         => WebSearch
      case _                                              => Manual
    }

  def label(source: String): String =
    normalize(source) match {
      case TaughtByUser   => "群友教的"
      case NightlyExtract => "夜间提炼"
      case Legacy         => "遗留"
      case WebSearch      => "联网搜索"
      case _              => "主人录入"
    }
}

object NetSenseConfidence {
  def clamp(n: Int): Int = math.max(1, math.min(5, n))

  def label(n: Int): String =
    clamp(n) match {
      case 1 => "很低"
      case 2 => "低"
      case 3 => "中"
      case 4 => "高"
      case _ => "很高"
    }

  def parse(raw: String): Option[Int] = {
    val t = Option(raw).map(_.trim).getOrElse("")
    t.toIntOption.filter(n => n >= 1 && n <= 5).orElse {
      t match {
        case "很低"       => Some(1)
        case "低"         => Some(2)
        case "中" | "中等" => Some(3)
        case "高"         => Some(4)
        case "很高"       => Some(5)
        case _            => None
      }
    }
  }
}

object NetSenseAliasCodec {
  def encode(names: Iterable[String]): String = SocialAliasCodec.encode(names)
  def decode(raw: String): List[String] = SocialAliasCodec.decode(raw)
  def merge(existing: String, observed: Iterable[String]): String =
    SocialAliasCodec.merge(existing, observed)
}

final case class NetSenseDraft(
  term: String,
  meaning: String,
  aliases: List[String] = Nil,
  usageHint: String = "",
  relatedTerms: List[String] = Nil,
  source: String = NetSenseSources.TaughtByUser,
  confidence: Int = 3,
)
