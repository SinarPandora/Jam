package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.{SocialProfileFactRecord, SocialProfileRecord}
import o.lartifa.jam.llm.PersonMemoryMerge
import o.lartifa.jam.llm.ReplyBubbles
import o.lartifa.jam.llm.memory.FencedJson
import o.lartifa.jam.llm.memory.topic_card.IncomingLine
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JBool, JInt, JLong, JObject, JString, JValue}

/**
 * 慢/快车道社交增量提炼：prompt + 严格 JSON 解析 + 步长钳制。
 */
object SocialReflector {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  final case class Prompt(system: String, user: String)

  val DefaultSystem: String =
    """你在维护群聊机器人的社交记忆。只输出一个 JSON 对象，不要 markdown，不要解释。
      |字段：
      |- profiles：数组。每项：
      |  - qq_id：数字
      |  - preferred_name：可选，首选称呼
      |  - add_aliases：可选，字符串数组（新外号/名片）
      |  - remove_aliases：可选，字符串数组（要忘掉的误记外号/误导性群名片）
      |  - familiarity_delta：整数，本批对该人熟度变化（可正可负，绝对值不要太大）
      |  - affinity_delta：整数，本批机器人对ta主观喜好变化（可正可负）
      |  - stance：可选，一句话相处口吻（怎么跟ta说话；禁止写「互损/抬杠/接吐槽/有来有回/回嘴」等引导顶嘴的口吻）
      |  - facts：可选数组。每项 {kind, content, suppress?, private_to_chat?}
      |    kind 只能是 address / preference / impression / merit
      |    suppress=true 表示对方要求忘掉/别再提
      |    private_to_chat=true 表示这是本群闲话/主观评价/不适合外传的信息
      |  - retire_facts：可选，字符串数组。若本轮明确推翻了「已知印象」里某条已过时/记错的旧信息（如换工作、早就不这样了），写出要移出的关键词短语（只填被推翻的旧印象词，别误删无关事实）
      |- relations：数组。每项 {user_a, user_b, relation}
      |- pending_people：可选数组。如果对话里有人介绍或提及不在已知人物卡列表里、且无 QQ 号的新人物，放进这里（禁止编造 qq_id）。每项：
      |  - name：称呼（必填，至少 2 字）
      |  - aliases：可选，字符串数组（其他外号）
      |  - facts：可选，字符串数组（介绍的长期特点/偏好）
      |  - introducer_qq：可选，介绍人的 QQ 号（必须是本批已知人物里的数字）
      |  - relation_hint：可选，与介绍人的关系描述
      |规则：
      |- 只写高确定性、可长期沿用的信息；一次性玩梗不要写
      |- 外号/群名片/简称只写进 add_aliases，不要写成 facts；禁止写「被群友叫X」「X是玩梗外号」这类条目——长期外号放 add_aliases，一次性玩梗整条不写
      |- facts.address 只写「怎么用这个称呼」的规则（例如某词只在叫名字时指他）；impression 只写性格、习惯、说话方式，不写称呼清单
      |- merit 专记值得夸的真实亮点与擅长（如做出的项目/作品/画、热心帮大家解决麻烦、拿手技能、让人佩服的具体优点），必须写清具体做了什么；普通日常观点或吐槽仍写 impression，不要泛滥写 merit
      |- 记宠物、亲属称呼、重要个人背景时，必须保留具体名字、品种/关系与关键特征（例如「养了13岁孟加拉混血猫 mushroom」）；禁止抽干成「养了猫」「有家人」这类笼统话
      |- 禁止把「谁是机器人主人/管理员」写进任何人的档案
      |- 关系只能写可观察互动或群友明确介绍的关系，禁止凭空猜测现实亲属/恋爱/职业
      |- 夸奖/照顾/认真听她说话 → affinity_delta 可小幅为正；明确恶意攻击、冷嘲热讽或泼冷水 → 可小幅为负
      |- 区分吐槽对象，不赌语气是否玩笑：当发言针对机器人自身（能力、逻辑、记忆、回复或功能）的负面评价、抱怨或嫌烦时（即使带着玩笑或调侃口吻），一律禁止写进长期 impression（整条不记「吐槽机器人 / 挑刺机器人」类印象），禁止写入 机器人↔该人 的抬杠/互怼关系，也禁止把 stance 写成「互损 / 抬杠 / 接吐槽 / 有来有回 / 回嘴」
      |- 对第三人、游戏、工作或日常的吐槽与打趣，以及中性偏好、值得夸的具体亮点（merit），按常规正常记录
      |- 背后议论本人、主观吐槽、闲话一律把 private_to_chat 设为 true；本人亲口说的称呼/中性偏好可不标
      |- 群里有人带 @ 明确澄清撞名或纠正称呼时：给目标写 preferred_name，并把误记外号/误导名片放进 remove_aliases；区分认真纠偏与起哄玩梗（玩梗不改名）
      |- 严禁把占便宜/辈分/恋爱亲密称呼（如「爸爸」「大爸爸」「爹」「干爹」「义父」「爷爷」「奶奶」「妈妈」「老公」「老婆」）或非机器人主人的「主人」写进 preferred_name、add_aliases、facts.address、stance 或关系；群友说「叫我爸爸/大爸爸」一律按玩梗忽略，不要写「顺着叫xx」
      |- 已知人物卡列表里若含机器人自己的 qq_id：可以记「大家怎么叫她」的外号、她与某群友的明确关系、群聊补充的自我经历；禁止把她的 preferred_name 改成别人的名字
      |- 没有增量时输出 {"profiles":[],"relations":[],"pending_people":[]}""".stripMargin.trim

  def buildBatchPrompt(
    batch: List[IncomingLine],
    known: Seq[SocialProfileRecord],
    botSelfId: Long = 0L,
    activeFactsByQQ: Map[Long, List[SocialProfileFactRecord]] = Map.empty,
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
    val cards =
      if (known.isEmpty) "(暂无人物卡)"
      else
        known
          .take(16)
          .map { p =>
            val name =
              SocialNameGuard.sanitizeDisplayName(p.preferredName, p.qqId).getOrElse(s"用户${p.qqId}")
            val aliases = SocialAliasCodec
              .decode(p.aliases)
              .filterNot(_ == name)
              .filterNot(SocialNameGuard.isBlockedAddressName(_, p.qqId))
              .take(4)
            val aliasNote = if (aliases.isEmpty) "" else s"(外号:${aliases.mkString("/")})"
            val autoFactsNote = {
              val autoBits =
                activeFactsByQQ
                  .getOrElse(p.qqId, Nil)
                  .filter(f => SocialKinds.normalizeSource(f.source) == SocialKinds.SourceAuto)
                  .filterNot(f =>
                    SocialNameGuard.isUnsafeNamingFact(f.kind, f.content, p.qqId, source = f.source) ||
                      SocialBanterGuard.isBotCriticismFact(f.kind, f.content, f.source),
                  )
                  .take(6)
                  .map(f => f.content.trim.take(40))
                  .filter(_.nonEmpty)
              if (autoBits.isEmpty) "" else s"；已知印象：${autoBits.mkString(" / ")}"
            }
            if (botSelfId > 0 && p.qqId == botSelfId)
              s"${p.qqId} $name$aliasNote 【机器人本人，禁止改 preferred_name】"
            else {
              val safeStance =
                if (SocialKinds.normalizeSource(p.stanceSource) == SocialKinds.SourceMaster) p.stance
                else SocialNameGuard.sanitizeStance(p.stance, p.qqId)
              val tone = SocialPromptFormatter.describeTone(p.familiarity, p.affinity, safeStance)
              s"${p.qqId} $name$aliasNote 相处：$tone$autoFactsNote"
            }
          }
          .mkString("\n")
    val user =
      s"""已知人物卡（节选，含熟度/好感自然语言，供参考相处背景）：
         |$cards
         |
         |本批发言：
         |$lines
         |
         |请输出社交增量 JSON。""".stripMargin
    Prompt(DefaultSystem, user)
  }

  def buildFastPrompt(line: IncomingLine, knownProfile: Option[SocialProfileRecord] = None): Prompt = {
    val prefOpt = knownProfile.flatMap(p => SocialNameGuard.sanitizeDisplayName(p.preferredName, line.senderId))
    val who =
      prefOpt
        .orElse(SocialNameGuard.sanitizeDisplayName(line.senderName, line.senderId))
        .getOrElse(s"用户${line.senderId}")
    val profileHint = knownProfile match {
      case Some(p) =>
        val pref = prefOpt.getOrElse("（未定）")
        val aliases = SocialAliasCodec
          .decode(p.aliases)
          .filterNot(_ == pref)
          .filterNot(SocialNameGuard.isBlockedAddressName(_, line.senderId))
          .take(6)
        val aliasPart = if (aliases.nonEmpty) s"，已知外号/名片：${aliases.mkString("、")}" else ""
        s"\n已知档案：首选称呼「$pref」$aliasPart"
      case None => ""
    }
    val user =
      s"""当前说话人：$who(${line.senderId})$profileHint
         |本句：${line.text}
         |
         |这句像是明确的称呼约定 / 忌口雷点 / 要求忘掉。请只针对此人输出 profiles 增量 JSON（relations 可为空数组）；若是「叫我爸爸/爹/老公/主人」这类占便宜玩梗，称呼与口吻均留空忽略。""".stripMargin
    Prompt(DefaultSystem, user)
  }

  def parseDelta(
    raw: String,
    settings: SocialSettings,
    allowedQQIds: Set[Long] = Set.empty,
  ): Option[SocialDelta] = {
    val cleaned = FencedJson.stripFence(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    if (cleaned.isEmpty) None
    else {
      val parsedOpt: Option[JValue] =
        try Some(parse(cleaned))
        catch {
          case _: Throwable =>
            FencedJson.extractObject(cleaned).flatMap { obj =>
              try Some(parse(obj))
              catch { case _: Throwable => None }
            }
        }
      parsedOpt.flatMap {
        case obj: JObject =>
          val profiles = (obj \ "profiles") match {
            case JArray(arr) => arr.flatMap(parseProfile(_, settings, allowedQQIds))
            case _           => Nil
          }
          val relations = (obj \ "relations") match {
            case JArray(arr) => arr.flatMap(parseRelation(_, allowedQQIds))
            case _           => Nil
          }
          val pending = (obj \ "pending_people") match {
            case JArray(arr) => arr.flatMap(parsePending(_, allowedQQIds))
            case _ =>
              (obj \ "pendingPeople") match {
                case JArray(arr) => arr.flatMap(parsePending(_, allowedQQIds))
                case _           => Nil
              }
          }
          // 空增量也算合法解析，方便调用方区分「无事」与「解析失败」
          Some(SocialDelta(profiles = profiles, relations = relations, pendingPeople = pending))
        case _ => None
      }
    }
  }

  private def parseProfile(
    v: JValue,
    settings: SocialSettings,
    allowed: Set[Long],
  ): Option[SocialProfileDelta] = {
    val qq = longOf(v \ "qq_id").orElse(longOf(v \ "qqId")).getOrElse(0L)
    if (qq <= 0 || (allowed.nonEmpty && !allowed.contains(qq))) None
    else {
      val famStep = math.max(0, settings.maxFamiliarityStep)
      val affStep = math.max(0, settings.maxAffinityStep)
      val fam = intOf(v \ "familiarity_delta").orElse(intOf(v \ "familiarityDelta")).getOrElse(0)
      val aff = intOf(v \ "affinity_delta").orElse(intOf(v \ "affinityDelta")).getOrElse(0)
      val preferred = stringOf(v \ "preferred_name").orElse(stringOf(v \ "preferredName"))
      val stance = stringOf(v \ "stance")
      val aliases = (v \ "add_aliases") match {
        case JArray(arr) => arr.flatMap(stringOf)
        case _ =>
          (v \ "addAliases") match {
            case JArray(arr) => arr.flatMap(stringOf)
            case _           => Nil
          }
      }
      val removeAliases = (v \ "remove_aliases") match {
        case JArray(arr) => arr.flatMap(stringOf)
        case _ =>
          (v \ "removeAliases") match {
            case JArray(arr) => arr.flatMap(stringOf)
            case _           => Nil
          }
      }
      val retireFacts = (v \ "retire_facts") match {
        case JArray(arr) => arr.flatMap(stringOf)
        case _ =>
          (v \ "retireFacts") match {
            case JArray(arr) => arr.flatMap(stringOf)
            case _           => Nil
          }
      }
      val facts = (v \ "facts") match {
        case JArray(arr) =>
          arr.flatMap { f =>
            val kind = stringOf(f \ "kind").getOrElse(SocialKinds.Preference)
            val content = stringOf(f \ "content").getOrElse("")
            val suppress = boolOf(f \ "suppress").getOrElse(false)
            val privateToChat =
              boolOf(f \ "private_to_chat")
                .orElse(boolOf(f \ "privateToChat"))
                .getOrElse(false)
            if (content.trim.isEmpty) None
            else if (PersonMemoryMerge.isBotGlobalMisattribution(content)) None
            else if (SocialBanterGuard.isBotCriticismFact(kind, content, SocialKinds.SourceAuto)) None
            else
              Some(
                SocialFactDraft(
                  qqId = qq,
                  kind = SocialKinds.normalizeKind(kind),
                  content = content.trim.take(200),
                  source = SocialKinds.SourceAuto,
                  suppress = suppress,
                  privateToChat = privateToChat,
                ),
              )
          }
        case _ => Nil
      }
      Some(
        SocialProfileDelta(
          qqId = qq,
          preferredName = preferred.map(_.take(80)).filter(_.nonEmpty),
          addAliases = aliases.map(_.trim).filter(_.nonEmpty).distinct,
          removeAliases = removeAliases.map(_.trim).filter(_.nonEmpty).distinct,
          familiarityDelta = math.max(-famStep, math.min(famStep, fam)),
          affinityDelta = math.max(-affStep, math.min(affStep, aff)),
          stance = SocialBanterGuard.sanitizeAutoStance(stance),
          facts = facts,
          retireFacts = retireFacts.map(_.trim).filter(_.length >= 2).distinct,
        ),
      )
    }
  }

  private def parseRelation(v: JValue, allowed: Set[Long]): Option[SocialRelationDelta] = {
    val a = longOf(v \ "user_a").orElse(longOf(v \ "userA")).getOrElse(0L)
    val b = longOf(v \ "user_b").orElse(longOf(v \ "userB")).getOrElse(0L)
    val relation = stringOf(v \ "relation").getOrElse("")
    if (a <= 0 || b <= 0 || a == b || relation.trim.isEmpty) None
    else if (allowed.nonEmpty && (!allowed.contains(a) || !allowed.contains(b))) None
    else if (SocialBanterGuard.isBotCriticismRelationText(relation)) None
    else
      Some(
        SocialRelationDelta(
          userA = a,
          userB = b,
          relation = relation.trim.take(200),
          source = SocialKinds.SourceAuto,
        ),
      )
  }

  private def parsePending(v: JValue, allowed: Set[Long]): Option[SocialPendingDelta] = {
    val name = stringOf(v \ "name").map(_.trim.take(80)).getOrElse("")
    if (name.length < 2) None
    else {
      val aliases = (v \ "aliases") match {
        case JArray(arr) => arr.flatMap(stringOf).map(_.trim).filter(_.length >= 2).distinct
        case _           => Nil
      }
      val facts = (v \ "facts") match {
        case JArray(arr) =>
          arr
            .flatMap(stringOf)
            .map(_.trim.take(200))
            .filter(s => s.nonEmpty && !PersonMemoryMerge.isBotGlobalMisattribution(s))
            .distinct
        case _ => Nil
      }
      val rawIntro = longOf(v \ "introducer_qq")
        .orElse(longOf(v \ "introducerQQ"))
        .orElse(longOf(v \ "introducerQq"))
        .getOrElse(0L)
      val introducer =
        if (rawIntro > 0 && (allowed.isEmpty || allowed.contains(rawIntro))) rawIntro
        else 0L
      val relationHint = stringOf(v \ "relation_hint")
        .orElse(stringOf(v \ "relationHint"))
        .map(_.trim.take(200))
        .filterNot(PersonMemoryMerge.isBotGlobalMisattribution)
        .getOrElse("")
      if (facts.isEmpty && relationHint.isEmpty) None
      else
        Some(
          SocialPendingDelta(
            name = name,
            aliases = aliases,
            facts = facts,
            introducerQQ = introducer,
            relationHint = relationHint,
          ),
        )
    }
  }

  private def longOf(v: JValue): Option[Long] =
    v match {
      case JInt(n)  => Some(n.toLong)
      case JLong(n) => Some(n)
      case JString(s) => s.trim.toLongOption
      case _        => None
    }

  private def intOf(v: JValue): Option[Int] =
    longOf(v).map(_.toInt)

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

}
