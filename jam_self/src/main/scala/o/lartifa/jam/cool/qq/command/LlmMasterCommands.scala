package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.MasterEverywhereCommand
import o.lartifa.jam.llm.{
  LlmChatConfig,
  LlmChatSessionGate,
  LlmThinkGate,
  LlmVisionGate,
  LlmWebSearchGate,
  RemindTimeParse,
  ReplyThinkStats,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.llm.memory.net_sense.{NetSenseConfidence, NetSenseMemoryService}
import o.lartifa.jam.llm.memory.preference.PreferenceMemoryService
import o.lartifa.jam.llm.memory.social.{
  FamiliarityTier,
  SocialAliasCodec,
  SocialKinds,
  SocialPromptFormatter,
}
import o.lartifa.jam.pool.{
  BotSchedulePool,
  ChatTopicCardPool,
  ExpressionJargonPool,
  PersonNotesPool,
  SemanticEmojiPool,
  SocialMemoryPool,
}
import zio.{Task, ZIO}

import java.time.format.DateTimeFormatter
import scala.util.matching.Regex

/**
 * 闲聊相关主人入口（运营可用 A）：笔记 / 话题卡 / 社交 / 喜好 / 网感词条 / 说法 / 黑话 / 表情 / 提醒 / 状态。
 */
object LlmMasterCommands {

  private val DueFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
  private val TopicTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
  private val AtOrQq: Regex = """(?:\[CQ:at,(?:[^\[\]]*?,)?qq=)?(\d+)(?:,[^\]]*)?\]?""".r

  def commands: List[MasterEverywhereCommand] = List(
    EnableChat,
    DisableChat,
    EnableWebSearch,
    DisableWebSearch,
    EnableVision,
    DisableVision,
    EnableThink,
    DisableThink,
    UpsertNote,
    ShowNote,
    DeleteNote,
    ListTopics,
    DeleteTopic,
    ClearTopics,
    ShowPerson,
    EditImpression,
    RememberRelation,
    ForgetRelation,
    DeletePerson,
    ShowPreferences,
    AddPreference,
    ForgetPreference,
    ClearPreferences,
    ListNetSense,
    ReviseNetSense,
    DeleteNetSense,
    AddExpression,
    AddJargon,
    AddEmoji,
    ScheduleRemind,
    CancelRemind,
    ListReminds,
    ChatStatus,
  )

  private[command] def parseQq(raw: String): Option[Long] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap {
      case AtOrQq(id) => id.toLongOption
      case other      => other.toLongOption
    }

  private[command] sealed trait ImpressionEdit
  private[command] object ImpressionEdit {
    final case class SetName(name: String) extends ImpressionEdit
    final case class SetStance(stance: String) extends ImpressionEdit
    final case class AddFact(content: String) extends ImpressionEdit
    final case class RemoveAlias(alias: String) extends ImpressionEdit
  }

  private val NamePrefix: Regex = """^称呼[:：]\s*(.+)$""".r
  private val StancePrefix: Regex = """^(?:口吻|相处)[:：]\s*(.+)$""".r

  private val RemoveAliasPrefix: Regex = """^删外号[:：]\s*(.+)$""".r

  private[command] def parseImpressionEdit(raw: String): Option[ImpressionEdit] = {
    val content = Option(raw).map(_.trim).getOrElse("")
    if (content.isEmpty) None
    else
      content match {
        case NamePrefix(v) if v.trim.nonEmpty         => Some(ImpressionEdit.SetName(v.trim))
        case StancePrefix(v) if v.trim.nonEmpty       => Some(ImpressionEdit.SetStance(v.trim))
        case RemoveAliasPrefix(v) if v.trim.nonEmpty  => Some(ImpressionEdit.RemoveAlias(v.trim))
        case other                                    => Some(ImpressionEdit.AddFact(other))
      }
  }

  private object EnableChat extends MasterEverywhereCommand("开闲聊") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmChatSessionGate.enable(ChatInfo(chat)).as("已打开本会话闲聊")
  }

  private object DisableChat extends MasterEverywhereCommand("关闲聊") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmChatSessionGate.disable(ChatInfo(chat)).as("已关闭本会话闲聊")
  }

  private object EnableWebSearch extends MasterEverywhereCommand("开搜索") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmWebSearchGate.enable().as("已打开网络搜索")
  }

  private object DisableWebSearch extends MasterEverywhereCommand("关搜索") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmWebSearchGate.disable().as("已关闭网络搜索")
  }

  private object EnableVision extends MasterEverywhereCommand("开看图") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmVisionGate.enable().as("已打开看图")
  }

  private object DisableVision extends MasterEverywhereCommand("关看图") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmVisionGate.disable().as("已关闭看图")
  }

  private object EnableThink extends MasterEverywhereCommand("开思考") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmThinkGate.enable().as("已打开思考")
  }

  private object DisableThink extends MasterEverywhereCommand("关思考") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      LlmThinkGate.disable().as("已关闭思考")
  }

  private object UpsertNote extends MasterEverywhereCommand("记笔记") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：记笔记 QQ号 内容")
      else {
        args.head.toLongOption match {
          case None => ZIO.succeed("请写正确的 QQ 号")
          case Some(qid) =>
            val note = args.tail.mkString(" ").trim
            if (note.isEmpty) ZIO.succeed("笔记内容不能为空")
            else PersonNotesPool.shared.addMasterFact(qid, note).as(s"已记下「$qid」")
        }
      }
  }

  private object ShowNote extends MasterEverywhereCommand("看笔记") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：看笔记 QQ号")
      else
        args.head.toLongOption match {
          case None => ZIO.succeed("请写正确的 QQ 号")
          case Some(qid) =>
            PersonNotesPool.shared.getNote(qid).map {
              case Some(note) => s"「$qid」：\n$note"
              case None       => s"还没有「$qid」的笔记"
            }
        }
  }

  private object DeleteNote extends MasterEverywhereCommand("删笔记") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：删笔记 QQ号；或 删笔记 QQ号 关键词")
      else
        args.head.toLongOption match {
          case None => ZIO.succeed("请写正确的 QQ 号")
          case Some(qid) =>
            val keyword = args.drop(1).mkString(" ").trim
            if (keyword.isEmpty)
              PersonNotesPool.shared.deleteNote(qid).as(s"已整本删掉「$qid」的笔记")
            else
              PersonNotesPool.shared
                .deleteByKeyword(qid, keyword, LlmChatConfig.config.personSuppressTtlMs)
                .map {
                  case Nil => s"「$qid」的笔记里没有匹配「$keyword」的条目"
                  case hit =>
                    val lines = hit.map(c => s"- $c").mkString("\n")
                    s"已从「$qid」删掉 ${hit.size} 条，并暂时不再自动记回：\n$lines"
                }
        }
  }

  private object ListTopics extends MasterEverywhereCommand("看话题") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] = {
      val limit = args.headOption.flatMap(_.toIntOption).getOrElse(8).max(1).min(20)
      val scope = ChatInfo(chat)
      ChatTopicCardPool.shared.listLatest(scope, limit).map { rows =>
        if (rows.isEmpty) "本会话还没有话题卡"
        else
          rows
            .map { r =>
              val summary = Option(r.summary).map(_.trim).getOrElse("")
              val short =
                if (summary.length > 60) summary.take(60) + "…"
                else summary
              s"#${r.id} [${r.lastActiveAt.format(TopicTimeFmt)}] ${r.title}（${r.messageCount}句）：$short"
            }
            .mkString("\n")
      }
    }
  }

  private object DeleteTopic extends MasterEverywhereCommand("删话题") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：删话题 编号")
      else
        args.head.toLongOption match {
          case None => ZIO.succeed("请写话题编号")
          case Some(id) =>
            ChatTopicCardPool.shared.deleteById(ChatInfo(chat), id).map {
              case true  => s"已删掉话题 #$id"
              case false => s"本会话没有话题 #$id"
            }
        }
  }

  private object ClearTopics extends MasterEverywhereCommand("清话题") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      ChatTopicCardPool.shared.clearChat(ChatInfo(chat)).map { n =>
        if (n <= 0) "本会话没有话题卡可清"
        else s"已清空本会话 $n 张话题卡"
      }
  }

  private object ShowPerson extends MasterEverywhereCommand("看人") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：看人 @群友  或  看人 QQ号")
      else
        parseQq(args.head) match {
          case None => ZIO.succeed("请写正确的 QQ 号或 @群友")
          case Some(qid) =>
            val pool = SocialMemoryPool.shared
            val viewer = ChatInfo(chat)
            for {
              profileOpt <- pool.getProfile(qid)
              facts <- pool.listActiveFactsFor(qid, viewer)
              relations <- pool.listRelationsFor(qid, viewer)
              relatedIds = relations.flatMap(r => List(r.userA, r.userB)).distinct
              relatedProfiles <- pool.getProfiles(relatedIds)
            } yield (profileOpt, facts, relations) match {
              case (None, Nil, Nil) =>
                s"还没有「$qid」的社交档案"
              case (profileOpt, facts, relations) =>
                def labelOf(id: Long): String =
                  relatedProfiles
                    .get(id)
                    .orElse(if (id == qid) profileOpt else None)
                    .map(_.preferredName.trim)
                    .filter(_.nonEmpty)
                    .map(n => s"「$n」($id)")
                    .getOrElse(id.toString)
                val name =
                  profileOpt
                    .map(_.preferredName)
                    .map(_.trim)
                    .filter(_.nonEmpty)
                    .getOrElse(s"用户$qid")
                val aliases =
                  profileOpt
                    .map(pr => SocialAliasCodec.decode(pr.aliases).mkString("、"))
                    .filter(_.nonEmpty)
                val tone =
                  profileOpt
                    .map(pr => SocialPromptFormatter.describeTone(pr.familiarity, pr.affinity, pr.stance))
                    .getOrElse("暂无态度")
                val tier =
                  profileOpt
                    .map(pr => FamiliarityTier.label(FamiliarityTier.fromScore(pr.familiarity)))
                    .getOrElse("陌生")
                val factLines =
                  if (facts.isEmpty) "（暂无印象条目）"
                  else
                    facts
                      .map { f =>
                        val scope = SocialKinds.scopeLabel(f.scope)
                        s"- [${scope}/${f.kind}/${f.source}] ${f.content}"
                      }
                      .mkString("\n")
                val relLines =
                  if (relations.isEmpty) "（暂无关系边）"
                  else
                    relations
                      .map { r =>
                        val scope = SocialKinds.scopeLabel(r.scope)
                        s"- [${scope}] ${labelOf(r.userA)}<->${labelOf(r.userB)}：${r.relation}（印证${r.evidenceCount}）"
                      }
                      .mkString("\n")
                val aliasLine = aliases.map(a => s"外号：$a\n").getOrElse("")
                s"""「$name」($qid)
                   |熟度档：$tier
                   |相处：$tone
                   |${aliasLine}印象：
                   |$factLines
                   |关系：
                   |$relLines""".stripMargin
            }
        }
  }

  private object ShowPreferences extends MasterEverywhereCommand("看喜好") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      PreferenceMemoryService.shared.listForMaster()
  }

  private object AddPreference extends MasterEverywhereCommand("加喜好") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2)
        ZIO.succeed("请这样写：加喜好 喜欢|好奇|无感|讨厌 主题 [理由]")
      else {
        val stance = args.head
        val topic = args(1)
        val reason = args.drop(2).mkString(" ").trim
        PreferenceMemoryService.shared.addMaster(stance, topic, reason)
      }
  }

  private object ForgetPreference extends MasterEverywhereCommand("忘喜好") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：忘喜好 主题")
      else PreferenceMemoryService.shared.forget(args.mkString(" ").trim)
  }

  private object ClearPreferences extends MasterEverywhereCommand("清喜好") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      PreferenceMemoryService.shared.clearLearned()
  }

  private object EditImpression extends MasterEverywhereCommand("改印象") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2)
        ZIO.succeed("请这样写：改印象 @群友 内容（可写「称呼：xx」「口吻：xx」或「删外号：xx」）")
      else
        parseQq(args.head) match {
          case None => ZIO.succeed("请写正确的 QQ 号或 @群友")
          case Some(qid) =>
            val content = args.tail.mkString(" ").trim
            parseImpressionEdit(content) match {
              case None => ZIO.succeed("印象内容不能为空")
              case Some(edit) =>
                val pool = SocialMemoryPool.shared
                val ttl = LlmChatConfig.config.topicCard.social.suppressTtlDays
                edit match {
                  case ImpressionEdit.SetName(name) =>
                    pool.setPreferredName(qid, name).as(s"已记下「$qid」：$content")
                  case ImpressionEdit.SetStance(stance) =>
                    pool.setMasterStance(qid, stance).as(s"已记下「$qid」：$content")
                  case ImpressionEdit.AddFact(fact) =>
                    pool.addMasterFact(qid, fact).as(s"已记下「$qid」：$content")
                  case ImpressionEdit.RemoveAlias(alias) =>
                    pool
                      .removeAliasesAndSuppress(qid, List(alias), ttl, fromMaster = true)
                      .as(s"已从「$qid」删掉外号「$alias」，相关外号印象也会收起，暂时不会自动记回")
                }
            }
        }
  }

  private object RememberRelation extends MasterEverywhereCommand("记关系") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 3) ZIO.succeed("请这样写：记关系 @A @B 关系描述")
      else
        (parseQq(args.head), parseQq(args(1))) match {
          case (Some(a), Some(b)) =>
            val relation = args.drop(2).mkString(" ").trim
            if (relation.isEmpty) ZIO.succeed("请写上关系描述")
            else
              SocialMemoryPool.shared
                .upsertMasterRelation(a, b, relation)
                .as(s"已记下关系：$a <-> $b：$relation")
          case _ => ZIO.succeed("请写正确的两个 QQ 号或 @群友")
        }
  }

  private object ForgetRelation extends MasterEverywhereCommand("忘关系") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：忘关系 @A @B")
      else
        (parseQq(args.head), parseQq(args(1))) match {
          case (Some(a), Some(b)) =>
            SocialMemoryPool.shared.deleteRelation(a, b).map {
              case true  => s"已忘掉关系：$a <-> $b"
              case false => s"没有找到 $a 与 $b 的关系边"
            }
          case _ => ZIO.succeed("请写正确的两个 QQ 号或 @群友")
        }
  }

  private object DeletePerson extends MasterEverywhereCommand("删人") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：删人 @群友；或 删人 @群友 关键词")
      else
        parseQq(args.head) match {
          case None => ZIO.succeed("请写正确的 QQ 号或 @群友")
          case Some(qid) =>
            val keyword = args.drop(1).mkString(" ").trim
            val pool = SocialMemoryPool.shared
            val ttl = LlmChatConfig.config.topicCard.social.suppressTtlDays
            if (keyword.isEmpty)
              pool.clearPerson(qid).as(s"已清空「$qid」的社交档案与相关关系")
            else
              pool.suppressByKeyword(qid, keyword, ttl).map {
                case Nil => s"「$qid」没有匹配「$keyword」的印象条目，已记下抑制"
                case hit =>
                  val lines = hit.map(c => s"- $c").mkString("\n")
                  s"已从「$qid」删掉 ${hit.size} 条，并暂时不再自动记回：\n$lines"
              }
        }
  }

  private def usesComNetSense: Boolean = {
    val c = LlmChatConfig.config
    c.memoryEngine == "topic_card" && c.topicCard.netSense.enabled
  }

  private object ListNetSense extends MasterEverywhereCommand("看词条") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (!usesComNetSense)
        ZIO.succeed("网感词条只在 topic_card 引擎且开启 net_sense 时可用")
      else
        NetSenseMemoryService.shared.listForMaster(ChatInfo(chat))
  }

  private object ReviseNetSense extends MasterEverywhereCommand("改词条") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (!usesComNetSense)
        ZIO.succeed("网感词条只在 topic_card 引擎且开启 net_sense 时可用")
      else if (args.sizeIs < 2)
        ZIO.succeed("请这样写：改词条 词 新释义；或 改词条 词 可信度 中|高|低|1-5 新释义")
      else {
        val term = args.head
        val rest = args.tail
        val (confidence, meaningParts) =
          rest.headOption.flatMap(NetSenseConfidence.parse) match {
            case Some(n) => (Some(n), rest.drop(1))
            case None    => (None, rest)
          }
        val meaning = meaningParts.mkString(" ").trim
        if (meaning.isEmpty)
          ZIO.succeed("请写上新释义")
        else
          NetSenseMemoryService.shared.revise(ChatInfo(chat), term, meaning, confidence).map {
            case true  => s"已改「$term」→ $meaning"
            case false => s"本会话没有词条「$term」"
          }
      }
  }

  private object DeleteNetSense extends MasterEverywhereCommand("删词条") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (!usesComNetSense)
        ZIO.succeed("网感词条只在 topic_card 引擎且开启 net_sense 时可用")
      else if (args.isEmpty) ZIO.succeed("请这样写：删词条 词")
      else {
        val term = args.mkString(" ").trim
        NetSenseMemoryService.shared.forget(ChatInfo(chat), term).map {
          case true  => s"已删词条「$term」，一段时间内不会自动记回"
          case false => s"本会话没有词条「$term」"
        }
      }
  }

  private object AddExpression extends MasterEverywhereCommand("记说法") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：记说法 情境 说法")
      else {
        val situation = args.head
        val style = args.tail.mkString(" ").trim
        val scope = ChatInfo(chat)
        ExpressionJargonPool.shared
          .addExpression(scope, situation, style)
          .as(s"已记下说法：在「$situation」可以说「$style」")
      }
  }

  private object AddJargon extends MasterEverywhereCommand("记黑话") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：记黑话 词 释义")
      else {
        val term = args.head
        val meaning = args.tail.mkString(" ").trim
        val scope = ChatInfo(chat)
        if (usesComNetSense)
          NetSenseMemoryService.shared
            .rememberManual(scope, term, meaning)
            .as(s"已记下黑话：「$term」→ $meaning")
        else
          ExpressionJargonPool.shared
            .addJargon(scope, term, meaning)
            .as(s"已记下黑话：「$term」→ $meaning")
      }
  }

  private object AddEmoji extends MasterEverywhereCommand("记表情") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：记表情 关键词 图片链接或CQ")
      else {
        val keyword = args.head
        val payload = args.tail.mkString(" ").trim
        SemanticEmojiPool.shared.add(keyword, payload).as(s"已记下表情：「$keyword」")
      }
  }

  private object ScheduleRemind extends MasterEverywhereCommand("提醒", "定提醒") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：提醒 30分钟 内容  或  提醒 2026-12-01 20:00 内容")
      else {
        val dueOpt = RemindTimeParse.parse(args.head).orElse {
          if (args.sizeIs >= 3) RemindTimeParse.parse(s"${args.head} ${args(1)}")
          else None
        }
        dueOpt match {
          case None => ZIO.succeed("时间没看懂，可用「30分钟」或「2026-12-01 20:00」")
          case Some(due) =>
            val msgStart = if (RemindTimeParse.parse(args.head).isDefined) 1 else 2
            val message = args.drop(msgStart).mkString(" ").trim
            if (message.isEmpty) ZIO.succeed("请写上提醒内容")
            else
              BotSchedulePool.shared.schedule(ChatInfo(chat), due, message).map { id =>
                if (id <= 0) "提醒没存上，请稍后再试"
                else s"已记下提醒 #$id，到点会说：$message"
              }
        }
      }
  }

  private object CancelRemind extends MasterEverywhereCommand("取消提醒") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：取消提醒 编号")
      else
        args.head.toLongOption match {
          case None => ZIO.succeed("请写提醒编号")
          case Some(id) =>
            BotSchedulePool.shared.cancel(id).as(s"已取消提醒 #$id")
        }
  }

  private object ListReminds extends MasterEverywhereCommand("列提醒") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] = {
      val scope = ChatInfo(chat)
      BotSchedulePool.shared.listPending(scope).map { rows =>
        if (rows.isEmpty) "当前会话没有待办提醒"
        else
          rows
            .map(r => s"#${r.id} ${r.dueAt.format(DueFmt)} ${r.message}")
            .mkString("\n")
      }
    }
  }

  private object ChatStatus extends MasterEverywhereCommand("闲聊状态") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      ZIO.attempt {
        val c = LlmChatConfig.config
        val key = if (c.apiKey.isBlank) "未配置" else "已配置"
        val sessionOn = LlmChatSessionGate.isAllowed(ChatInfo(chat))
        val chatKey = ChatInfo(chat).serialize
        val prefOn = c.memoryEngine == "topic_card" && c.topicCard.preference.enabled
        val (innateCnt, masterCnt, learnedCnt) = PreferenceMemoryService.shared.cachedOriginCounts()
        val prefLine =
          if (prefOn) s"开（天生 $innateCnt / 主人 $masterCnt / 后天 $learnedCnt）"
          else "关"
        val netSenseOn = c.memoryEngine == "topic_card" && c.topicCard.netSense.enabled
        s"""总开关：${if (c.enabled) "开" else "关"}
           |本会话：${if (sessionOn) "开" else "关"}
           |记忆引擎：${c.memoryEngine}
           |社交记忆：${if (c.memoryEngine == "topic_card" && c.topicCard.social.enabled) "开" else "关"}
           |个人喜好：$prefLine
           |网感词条：${if (netSenseOn) "开" else "关"}
           |网络搜索：${if (LlmWebSearchGate.isEnabled) "开" else "关"}
           |看图：${if (LlmVisionGate.isEnabled) "开" else "关"}
           |思考：${if (LlmThinkGate.isEnabled) "开" else "关"}
           |认真思考：本会话 ${ReplyThinkStats.sessionSent(chatKey)} 次 / 启动后共 ${ReplyThinkStats.totalSent} 次
           |密钥：$key
           |模型：${c.model}
           |已开会话数：${LlmChatSessionGate.snapshot.size}
           |表达：${if (c.useExpression) "开" else "关"} / 黑话：${if (c.useJargon) "开" else "关"}
           |表情附带：${if (c.appendEmoji) "开" else "关"}
           |黑话自学习：${if (c.autoLearnJargon) "开" else "关"}
           |Focus 组：${c.focusGroups.size} / 共规划：${if (c.focusCoplan) "开" else "关"}""".stripMargin
      }.catchAll(_ => ZIO.succeed("闲聊配置还没加载好"))
  }
}
