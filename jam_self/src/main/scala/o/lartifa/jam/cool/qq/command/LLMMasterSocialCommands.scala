package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.MasterEverywhereCommand
import o.lartifa.jam.llm.LLMChatConfig
import o.lartifa.jam.llm.memory.social.{
  FamiliarityTier,
  SocialAliasCodec,
  SocialKinds,
  SocialPromptFormatter,
}
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.SocialMemoryPool
import zio.{Task, ZIO}

import scala.util.matching.Regex

/**
 * 主人社交口令：看人 / 改印象 / 关系 / 删人，以及 QQ 与印象编辑解析。
 * 从 [[LLMMasterCommands]] 外移压行数；聚合入口仍在 LLMMasterCommands.commands。
 */
private[command] object LLMMasterSocialCommands {

  private val AtOrQQ: Regex = """(?:\[CQ:at,(?:[^\[\]]*?,)?qq=)?(\d+)(?:,[^\]]*)?\]?""".r

  private[command] def parseQQ(raw: String): Option[Long] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap {
      case AtOrQQ(id) => id.toLongOption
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

  private[command] object ShowPerson extends MasterEverywhereCommand("看人") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：看人 @群友  或  看人 QQ号")
      else
        parseQQ(args.head) match {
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
                        val tier = SocialKinds.normalizeTier(f.memoryTier)
                        s"- [${scope}/${f.kind}/${f.source}/$tier] ${f.content}"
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

  private[command] object EditImpression extends MasterEverywhereCommand("改印象") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2)
        ZIO.succeed("请这样写：改印象 @群友 内容（可写「称呼：xx」「口吻：xx」或「删外号：xx」）")
      else
        parseQQ(args.head) match {
          case None => ZIO.succeed("请写正确的 QQ 号或 @群友")
          case Some(qid) =>
            val content = args.tail.mkString(" ").trim
            parseImpressionEdit(content) match {
              case None => ZIO.succeed("印象内容不能为空")
              case Some(edit) =>
                val pool = SocialMemoryPool.shared
                val ttl = LLMChatConfig.config.topicCard.social.suppressTtlDays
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

  private[command] object RememberRelation extends MasterEverywhereCommand("记关系") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 3) ZIO.succeed("请这样写：记关系 @A @B 关系描述")
      else
        (parseQQ(args.head), parseQQ(args(1))) match {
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

  private[command] object ForgetRelation extends MasterEverywhereCommand("忘关系") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.sizeIs < 2) ZIO.succeed("请这样写：忘关系 @A @B")
      else
        (parseQQ(args.head), parseQQ(args(1))) match {
          case (Some(a), Some(b)) =>
            SocialMemoryPool.shared.deleteRelation(a, b).map {
              case true  => s"已忘掉关系：$a <-> $b"
              case false => s"没有找到 $a 与 $b 的关系边"
            }
          case _ => ZIO.succeed("请写正确的两个 QQ 号或 @群友")
        }
  }

  private[command] object DeletePerson extends MasterEverywhereCommand("删人") {
    override def task(chat: ChatMessage, command: String, args: List[String]): Task[String] =
      if (args.isEmpty) ZIO.succeed("请这样写：删人 @群友；或 删人 @群友 关键词")
      else
        parseQQ(args.head) match {
          case None => ZIO.succeed("请写正确的 QQ 号或 @群友")
          case Some(qid) =>
            val keyword = args.drop(1).mkString(" ").trim
            val pool = SocialMemoryPool.shared
            val ttl = LLMChatConfig.config.topicCard.social.suppressTtlDays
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

  def commands: List[MasterEverywhereCommand] = List(
    ShowPerson,
    EditImpression,
    RememberRelation,
    ForgetRelation,
    DeletePerson,
  )
}
