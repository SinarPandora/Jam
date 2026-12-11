package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{BlocksSql, ChatTopicCardRecord, SocialProfileRecord}
import o.lartifa.jam.llm.memory.FencedJson
import o.lartifa.jam.llm.{LLMChatConfig, OpenAiChatClient, PersonMemoryMerge, ReplyBubbles}
import o.lartifa.jam.pool.SocialMemoryPool
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JString, JValue}
import zio.blocks.sql.zio.TransactorZIO
import _root_.zio.{Task, ZIO}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import zio.blocks.sql.*

/**
 * 历史话题卡一次性回扫：把适合长期保存的人物专名事实补进冷档案。
 */
final class SocialHistoryBackfill(
  pool: SocialMemoryPool = SocialMemoryPool.shared,
  chatClient: OpenAiChatClient = new OpenAiChatClient(() => LLMChatConfig.config),
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
  cfg: () => LLMChatConfig = () => LLMChatConfig.config,
  now: () => LocalDateTime = () => LocalDateTime.now(),
) {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  final case class Result(
    scannedCards: Int,
    writtenFacts: Int,
    skippedDuplicate: Int,
  )

  private val SystemPrompt: String =
    """你在从历史群聊话题卡里回填机器人的长期人物档案。
      |只输出一个 JSON 对象，不要 markdown，不要解释：
      |{"facts":[{"qq_id":123,"kind":"address|preference","content":"..."}]}
      |规则：
      |- 只能抽取可长期保留的具体事实：宠物名/品种/年龄、亲属与称呼约定、长期职业/设备/爱好、对方明确托付记住的事
      |- 必须保留专名与数字特征（如 mushroom、13岁、孟加拉混血）；禁止抽干成「养了猫」
      |- 禁止抽取一次性吐槽、无主玩梗、临时情绪、当场玩笑
      |- kind 只能是 address 或 preference；不要写 impression
      |- qq_id 必须来自给定人物列表；禁止编造
      |- 没有可写事实时输出 {"facts":[]}""".stripMargin

  def run(
    onlyQQ: Option[Long] = None,
    cardLimit: Int = 400,
    hotWithinDays: Int = 21,
  ): Task[Result] =
    if (cfg().resolvedReflectApiKey.isBlank) ZIO.succeed(Result(0, 0, 0))
    else {
      val tNow = now()
      pool.listAllProfiles().flatMap { profiles =>
        val usable =
          onlyQQ match {
            case Some(qq) if qq > 0 => profiles.filter(_.qqId == qq)
            case _                  => profiles
          }
        if (usable.isEmpty) ZIO.succeed(Result(0, 0, 0))
        else
          listRecentCards(math.max(1, cardLimit)).flatMap { cards =>
            val matched = cards.filter(c => cardMatchesAny(c, usable))
            val grouped = groupCardsByPerson(matched, usable)
            ZIO.foldLeft(grouped.toList)(Result(matched.size, 0, 0)) { case (acc, (qq, personCards)) =>
              backfillPerson(qq, usable.find(_.qqId == qq), personCards, tNow, hotWithinDays)
                .map(r =>
                  acc.copy(
                    writtenFacts = acc.writtenFacts + r.writtenFacts,
                    skippedDuplicate = acc.skippedDuplicate + r.skippedDuplicate,
                  ),
                )
                .catchAll(err => ZIO.logDebug(s"回扫 qq=$qq 失败：${err.getMessage}").as(acc))
            }
          }
      }
    }

  private def backfillPerson(
    qqId: Long,
    profile: Option[SocialProfileRecord],
    cards: List[ChatTopicCardRecord],
    tNow: LocalDateTime,
    hotWithinDays: Int,
  ): Task[Result] =
    if (qqId <= 0 || cards.isEmpty) ZIO.succeed(Result(0, 0, 0))
    else {
      val name =
        profile
          .flatMap(p => Option(p.preferredName).map(_.trim).filter(_.nonEmpty))
          .getOrElse(s"用户$qqId")
      val aliases = profile.map(p => SocialAliasCodec.decode(p.aliases)).getOrElse(Nil)
      val cardLines =
        cards
          .take(8)
          .zipWithIndex
          .map { case (c, i) =>
            s"${i + 1}. [${c.lastActiveAt}] ${c.title}｜${c.summary}｜参与：${c.participants}"
          }
          .mkString("\n")
      val user =
        s"""人物列表（只能给这些人写事实）：
           |- $qqId $name${if (aliases.isEmpty) "" else s"（外号：${aliases.mkString("/")}）"}
           |
           |历史话题卡：
           |$cardLines
           |
           |请输出长期事实 JSON。""".stripMargin
      for {
        raw <- chatClient.complete(SystemPrompt, user, maxTokensOverride = Some(1024), reflect = true)
        drafts = parseFacts(raw, Set(qqId))
        existing <- pool.listActiveFactsFor(qqId)
        hotCutoff = tNow.minus(math.max(1, hotWithinDays).toLong, ChronoUnit.DAYS)
        newestCardAt =
          cards
            .map(_.lastActiveAt)
            .sortBy(ts => (ts.toEpochSecond(java.time.ZoneOffset.UTC), ts.getNano))
            .lastOption
            .getOrElse(tNow)
        tier =
          if (!newestCardAt.isBefore(hotCutoff)) SocialKinds.TierHot
          else SocialKinds.TierCold
        written <- ZIO.foldLeft(drafts)((0, 0)) { case ((ok, skip), draft) =>
          val norm = SocialFactConsolidator.normalizeForDedupe(draft.content)
          val dup =
            existing.exists(f =>
              SocialKinds.normalizeKind(f.kind) == draft.kind &&
                SocialFactConsolidator.normalizeForDedupe(f.content) == norm,
            )
          if (dup || PersonMemoryMerge.isBotGlobalMisattribution(draft.content))
            ZIO.succeed((ok, skip + 1))
          else
            pool
              .insertFactWithTier(
                qqId = qqId,
                kind = draft.kind,
                content = draft.content,
                scope = SocialKinds.ScopeGlobal,
                sourceChat = "",
                memoryTier = tier,
                now = tNow,
              )
              .as((ok + 1, skip))
        }
      } yield Result(cards.size, written._1, written._2)
    }

  private def parseFacts(raw: String, allowed: Set[Long]): List[SocialFactDraft] = {
    val cleaned = FencedJson.stripFence(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    FencedJson
      .extractObject(cleaned)
      .flatMap { jsonStr =>
        try {
          parse(jsonStr) \ "facts" match {
            case JArray(arr) =>
              Some(arr.flatMap { v =>
                val qq = longOf(v \ "qq_id").orElse(longOf(v \ "qqId")).getOrElse(0L)
                val kind = stringOf(v \ "kind").getOrElse(SocialKinds.Preference)
                val content = stringOf(v \ "content").map(_.trim.take(200)).getOrElse("")
                if (qq <= 0 || !allowed.contains(qq) || content.isEmpty) None
                else if (SocialKinds.normalizeKind(kind) == SocialKinds.Impression) None
                else
                  Some(
                    SocialFactDraft(
                      qqId = qq,
                      kind = SocialKinds.normalizeKind(kind),
                      content = content,
                      source = SocialKinds.SourceAuto,
                      scope = SocialKinds.ScopeGlobal,
                    ),
                  )
              })
            case _ => None
          }
        } catch {
          case _: Throwable => None
        }
      }
      .getOrElse(Nil)
  }

  private def listRecentCards(limit: Int): Task[List[ChatTopicCardRecord]] = {
    val lim = SqlLiteral(math.max(1, limit).toString)
    transactor
      .connect {
        sql"""
          SELECT id, chat_type, chat_id, title, summary, participants,
                 message_count, first_msg_id, last_msg_id,
                 started_at, last_active_at, updated_at
          FROM chat_topic_cards
          ORDER BY last_active_at DESC, id DESC
          LIMIT $lim
        """.query[ChatTopicCardRecord]
      }
      .map(_.toList)
  }

  private def cardMatchesAny(card: ChatTopicCardRecord, profiles: Seq[SocialProfileRecord]): Boolean = {
    val blob =
      s"${Option(card.title).getOrElse("")}\n${Option(card.summary).getOrElse("")}\n${Option(card.participants).getOrElse("")}"
        .toLowerCase
    profiles.exists { p =>
      val names =
        (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases) ++ List(p.qqId.toString))
          .map(_.trim)
          .filter(_.nonEmpty)
      names.exists(n => blob.contains(n.toLowerCase))
    }
  }

  private def groupCardsByPerson(
    cards: List[ChatTopicCardRecord],
    profiles: Seq[SocialProfileRecord],
  ): Map[Long, List[ChatTopicCardRecord]] = {
    val out = scala.collection.mutable.HashMap.empty[Long, List[ChatTopicCardRecord]]
    cards.foreach { c =>
      val blob =
        s"${Option(c.title).getOrElse("")}\n${Option(c.summary).getOrElse("")}\n${Option(c.participants).getOrElse("")}"
          .toLowerCase
      profiles.foreach { p =>
        val names =
          (Option(p.preferredName).toList ++ SocialAliasCodec.decode(p.aliases) ++ List(p.qqId.toString))
            .map(_.trim)
            .filter(_.nonEmpty)
        if (names.exists(n => blob.contains(n.toLowerCase))) {
          val prev = out.getOrElse(p.qqId, Nil)
          out.update(p.qqId, c :: prev)
        }
      }
    }
    out.view.mapValues(_.reverse.distinctBy(_.id)).toMap
  }

  private def stringOf(v: JValue): Option[String] =
    v match {
      case JString(s) => Some(s)
      case _          => None
    }

  private def longOf(v: JValue): Option[Long] =
    v match {
      case org.json4s.JInt(n)  => Some(n.toLong)
      case org.json4s.JLong(n) => Some(n)
      case JString(s)          => s.trim.toLongOption
      case _                   => None
    }
}

object SocialHistoryBackfill {
  lazy val shared: SocialHistoryBackfill = new SocialHistoryBackfill()
}
