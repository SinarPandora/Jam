package o.lartifa.jam.llm.memory.social

import o.lartifa.jam.database.SocialProfileFactRecord
import o.lartifa.jam.llm.{PersonMemoryMerge, ReplyBubbles}
import org.json4s.jackson.JsonMethods.parse
import org.json4s.{DefaultFormats, JArray, JString, JValue}

/**
 * 夜间按人、按「作用域桶」整理社交记忆：
 * - global 桶只看 global 自身，物理不接触任何 chat 桶条目
 * - 每个 chat 桶以已整理好的 global 条目作只读对照：已被全局完整覆盖的 address/preference 可删掉，
 *   但主观评价（impression）与群内独有上下文绝不外泄或升格成全局，不同群之间也绝不合并
 * - source=master 与首选称呼锁定标记一律原样不动
 */
object SocialFactConsolidator {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  final case class BucketKey(scope: String, sourceChat: String)

  final case class Prompt(system: String, user: String)

  final case class BucketPartition(
    autoFacts: List[SocialProfileFactRecord],
    masterFacts: List[SocialProfileFactRecord],
  )

  val GlobalSystem: String =
    """你在夜间整理机器人对某人的「全局」长期记忆条目（所有群共用）。
      |只输出一个 JSON 对象，不要 markdown，不要解释：
      |{"facts":[{"kind":"address|preference","content":"..."}]}
      |规则：
      |- 没有新聊天；只能合并/精简现有条目，禁止编造新事实
      |- 语义重复、同一件事的不同说法、截断与扩写合并成一条完整表述
      |- 只合并能确定的等价项；真正并存的习惯分开保留
      |- 若两条自动条目互相矛盾（如旧状态已被新近况推翻，且下面按从新到旧排列），只保留较新的那条，删掉被推翻的旧条目
      |- kind 只能是 address（称呼规则/关系）或 preference（喜好/忌口/习惯）；禁止输出 impression
      |- 只读参考里的 master 条目不要重复输出
      |- 合并后条数应少于或明显精简于原条目""".stripMargin

  val ChatSystem: String =
    """你在夜间整理机器人对某人在「某一个群」内的记忆条目。
      |只输出一个 JSON 对象，不要 markdown，不要解释：
      |{"facts":[{"kind":"address|preference|impression","content":"..."}]}
      |规则：
      |- 没有新聊天；只能整理「当前群待整理条目」，禁止编造新事实
      |- 「全局已知」只是只读对照：如果本群某条 address 或 preference 已经被全局已知完整覆盖（意思一样、只是换种说法），可以直接删掉不要输出
      |- 个人主观评价（impression）、群内玩梗/中二设定、带本群上下文的细节：只能合并本群内部重复，绝对不能因为与全局挨边就全部删掉
      |- 本群内部的近义/重复条目（例如同一特点说了两三次）合并成更精炼的一条
      |- 若本群两条自动条目互相矛盾（下面按从新到旧排列），只保留较新的那条，删掉被推翻的旧条目
      |- 不要输出「全局已知」或「本群 master」里已经写过的内容
      |- 如果本群条目全是 address/preference 且已被全局完整覆盖，可返回 {"facts":[]}""".stripMargin

  def normalizeBucket(scope: String, sourceChat: String): BucketKey =
    if (SocialKinds.normalizeScope(scope) == SocialKinds.ScopeGlobal)
      BucketKey(SocialKinds.ScopeGlobal, "")
    else
      BucketKey(SocialKinds.ScopeChat, Option(sourceChat).map(_.trim).getOrElse(""))

  def normalizeForDedupe(raw: String): String =
    Option(raw).getOrElse("").replaceAll("\\s+", "").toLowerCase

  def isInternalLock(f: SocialProfileFactRecord): Boolean =
    Option(f.content).exists(_.startsWith(SocialKinds.MasterNameLockPrefix))

  def partitionByBucket(
    facts: Seq[SocialProfileFactRecord],
  ): Map[BucketKey, BucketPartition] = {
    val usable = facts.filterNot(isInternalLock)
    usable
      .groupBy(f => normalizeBucket(f.scope, f.sourceChat))
      .view
      .mapValues { list =>
        val (masters, autos) =
          list.toList.partition(f => SocialKinds.normalizeSource(f.source) == SocialKinds.SourceMaster)
        BucketPartition(autoFacts = autos.sortBy(_.id), masterFacts = masters.sortBy(_.id))
      }
      .toMap
  }

  def shouldConsolidateGlobal(
    globalAuto: List[SocialProfileFactRecord],
    minFacts: Int,
  ): Boolean =
    globalAuto.sizeIs >= math.max(2, minFacts)

  def shouldConsolidateChat(
    chatAuto: List[SocialProfileFactRecord],
    globalReadOnly: List[SocialProfileFactRecord],
    minFacts: Int,
  ): Boolean =
    if (chatAuto.isEmpty) false
    else if (chatAuto.sizeIs >= math.max(2, minFacts)) true
    else
      globalReadOnly.nonEmpty &&
      chatAuto.exists(f => SocialKinds.normalizeKind(f.kind) != SocialKinds.Impression)

  private def sortNewestFirst(facts: List[SocialProfileFactRecord]): List[SocialProfileFactRecord] =
    facts.sortBy { f =>
      val ts = Option(f.lastConfirmedAt)
      val sec = ts.map(-_.toEpochSecond(java.time.ZoneOffset.UTC)).getOrElse(0L)
      val nano = ts.map(-_.getNano).getOrElse(0)
      (sec, nano, -f.id)
    }

  def buildGlobalPrompt(
    autoFacts: List[SocialProfileFactRecord],
    masterFacts: List[SocialProfileFactRecord],
  ): Prompt = {
    val ordered = sortNewestFirst(autoFacts)
    val masterLines =
      if (masterFacts.isEmpty) "（无）"
      else masterFacts.map(f => s"- [${SocialKinds.normalizeKind(f.kind)}] ${f.content.trim}").mkString("\n")
    val autoLines =
      ordered.zipWithIndex.map { case (f, idx) =>
        s"${idx + 1}. [${SocialKinds.normalizeKind(f.kind)}] ${f.content.trim}"
      }.mkString("\n")
    val user =
      s"""已有 master 条目（只读参考，原样保留，不要在输出里重复）：
         |$masterLines
         |
         |待整理全局条目（共 ${ordered.size} 条，按从新到旧排列）：
         |$autoLines
         |
         |请输出合并后的 JSON：""".stripMargin
    Prompt(system = GlobalSystem, user = user)
  }

  def buildChatPrompt(
    sourceChat: String,
    chatAuto: List[SocialProfileFactRecord],
    chatMaster: List[SocialProfileFactRecord],
    globalReadOnly: List[SocialProfileFactRecord],
  ): Prompt = {
    val ordered = sortNewestFirst(chatAuto)
    val globalLines =
      if (globalReadOnly.isEmpty) "（无）"
      else globalReadOnly.map(f => s"- [${SocialKinds.normalizeKind(f.kind)}] ${f.content.trim}").mkString("\n")
    val masterLines =
      if (chatMaster.isEmpty) "（无）"
      else chatMaster.map(f => s"- [${SocialKinds.normalizeKind(f.kind)}] ${f.content.trim}").mkString("\n")
    val autoLines =
      ordered.zipWithIndex.map { case (f, idx) =>
        s"${idx + 1}. [${SocialKinds.normalizeKind(f.kind)}] ${f.content.trim}"
      }.mkString("\n")
    val label = if (sourceChat.trim.isEmpty) "未指定来源会话" else sourceChat.trim
    val user =
      s"""作用域：$label
         |
         |全局已知（只读对照，禁止修改，不要重复输出）：
         |$globalLines
         |
         |本群已有 master 条目（只读参考，原样保留，不要重复输出）：
         |$masterLines
         |
         |本群待整理条目（共 ${ordered.size} 条，按从新到旧排列）：
         |$autoLines
         |
         |请输出整理后的 JSON：""".stripMargin
    Prompt(system = ChatSystem, user = user)
  }

  /**
   * 解析并校验全局桶整理结果；不通过硬护栏则返回 None（保持原状不写库）。
   */
  def parseAndValidateGlobal(
    qqId: Long,
    raw: String,
    beforeAuto: List[SocialProfileFactRecord],
    masterReadOnly: List[SocialProfileFactRecord],
  ): Option[List[SocialFactDraft]] =
    parseFactArray(raw).flatMap { items =>
      val beforeHadImpression =
        beforeAuto.exists(f => SocialKinds.normalizeKind(f.kind) == SocialKinds.Impression)
      val masterKeys =
        masterReadOnly.map(f => SocialKinds.normalizeKind(f.kind) -> normalizeForDedupe(f.content)).toSet
      val deduped = dedupeDrafts(
        qqId = qqId,
        items = items,
        scope = SocialKinds.ScopeGlobal,
        sourceChat = "",
        allowImpression = beforeHadImpression,
        excludeKeys = masterKeys,
      )
      if (deduped.isEmpty) None
      else if (!isStrictReduction(beforeAuto, deduped)) None
      else Some(deduped)
    }

  /**
   * 解析并校验单个 chat 桶整理结果；严防印象被整体抹空、严防外泄到全局。
   */
  def parseAndValidateChat(
    qqId: Long,
    bucket: BucketKey,
    raw: String,
    beforeAuto: List[SocialProfileFactRecord],
    masterReadOnly: List[SocialProfileFactRecord],
    globalReadOnly: List[SocialProfileFactRecord],
  ): Option[List[SocialFactDraft]] =
    if (bucket.scope != SocialKinds.ScopeChat) None
    else
      parseFactArray(raw).flatMap { items =>
        val beforeHadImpression =
          beforeAuto.exists(f => SocialKinds.normalizeKind(f.kind) == SocialKinds.Impression)
        val excludeKeys =
          (masterReadOnly ++ globalReadOnly)
            .map(f => SocialKinds.normalizeKind(f.kind) -> normalizeForDedupe(f.content))
            .toSet
        val deduped = dedupeDrafts(
          qqId = qqId,
          items = items,
          scope = SocialKinds.ScopeChat,
          sourceChat = bucket.sourceChat,
          allowImpression = true,
          excludeKeys = excludeKeys,
        )
        val keptImpression = deduped.exists(_.kind == SocialKinds.Impression)
        if (beforeHadImpression && !keptImpression) {
          // 防线：原本有个人评价时，模型不得把它整桶删光
          None
        } else if (deduped.isEmpty && globalReadOnly.isEmpty) {
          None
        } else if (!isStrictReduction(beforeAuto, deduped)) {
          None
        } else {
          Some(deduped)
        }
      }

  private def dedupeDrafts(
    qqId: Long,
    items: List[(String, String)],
    scope: String,
    sourceChat: String,
    allowImpression: Boolean,
    excludeKeys: Set[(String, String)],
  ): List[SocialFactDraft] = {
    val seen = scala.collection.mutable.HashSet.empty[(String, String)]
    val out = List.newBuilder[SocialFactDraft]
    items.foreach { case (rawKind, rawContent) =>
      val content = Option(rawContent).map(_.trim.take(200)).getOrElse("")
      val normKind = SocialKinds.normalizeKind(rawKind)
      val kind =
        if (!allowImpression && normKind == SocialKinds.Impression) SocialKinds.Preference
        else normKind
      val key = kind -> normalizeForDedupe(content)
      if (
        content.nonEmpty &&
        !content.startsWith(SocialKinds.MasterNameLockPrefix) &&
        !PersonMemoryMerge.isBotGlobalMisattribution(content) &&
        !excludeKeys.contains(key) &&
        !seen.contains(key)
      ) {
        seen.add(key)
        out += SocialFactDraft(
          qqId = qqId,
          kind = kind,
          content = content,
          source = SocialKinds.SourceAuto,
          privateToChat = scope == SocialKinds.ScopeChat,
          scope = scope,
          sourceChat = if (scope == SocialKinds.ScopeGlobal) "" else sourceChat,
        )
      }
    }
    out.result()
  }

  private def isStrictReduction(
    before: List[SocialProfileFactRecord],
    after: List[SocialFactDraft],
  ): Boolean = {
    if (after.size < before.size) true
    else if (after.size > before.size) false
    else {
      val beforeChars = before.iterator.map(f => normalizeForDedupe(f.content).length).sum
      val afterChars = after.iterator.map(d => normalizeForDedupe(d.content).length).sum
      val sameContent =
        before.map(f => SocialKinds.normalizeKind(f.kind) -> normalizeForDedupe(f.content)).toSet ==
          after.map(d => SocialKinds.normalizeKind(d.kind) -> normalizeForDedupe(d.content)).toSet
      !sameContent && afterChars <= beforeChars - 10
    }
  }

  private[social] def parseFactArray(raw: String): Option[List[(String, String)]] = {
    val cleaned = stripJson(ReplyBubbles.stripThinking(Option(raw).getOrElse("")))
    extractObject(cleaned).flatMap { jsonStr =>
      try {
        parse(jsonStr) \ "facts" match {
          case JArray(arr) =>
            val rows = arr.flatMap { v =>
              val kind = stringOf(v \ "kind").getOrElse(SocialKinds.Preference)
              val content = stringOf(v \ "content").map(_.trim).getOrElse("")
              if (content.isEmpty) None else Some((kind, content))
            }
            Some(rows)
          case _ => None
        }
      } catch {
        case _: Throwable => None
      }
    }
  }

  private def stringOf(v: JValue): Option[String] =
    v match {
      case JString(s) => Some(s)
      case _          => None
    }

  private def stripJson(raw: String): String = {
    val t = Option(raw).map(_.trim).getOrElse("")
    if (t.startsWith("```")) {
      t.linesIterator
        .dropWhile(l => l.trim.startsWith("```"))
        .takeWhile(l => !l.trim.startsWith("```"))
        .mkString("\n")
        .trim
    } else t
  }

  private def extractObject(raw: String): Option[String] = {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start >= 0 && end > start) Some(raw.substring(start, end + 1))
    else None
  }
}
