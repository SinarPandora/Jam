package o.lartifa.jam.legacy

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.regex.Pattern
import scala.jdk.CollectionConverters.*

/**
 * 冻住两套并存的旧技术，不让它再长。
 *
 * 计数单位是文件，不是调用行：同一个文件里多写一行日志、或多写一处 `slick.`，数字不动。
 * 新文件用了旧栈，数字就加一。这样改格式、补一行日志不会让检查抖动，新代码换回旧栈会被挡住。
 *
 * Slick：只数「旧栈区域」以外、注释之外出现的 `slick.`（import、全限定名、配置字符串都算）。
 * 旧栈区域是现在还得留着的那几份：记忆库初始化、取出 Hikari 连接池、已生成的表、codegen、bot.conf。
 *
 * HyLogger：只数产品代码（`src/main/scala` 和插件）。注释之外出现
 * `cc.moecraft.logger` 或 `loggerFactory` 的文件算一个。
 * 不写 import、只调用 `JamContext.loggerFactory` 的文件也算。
 * 测试里给已有工厂赋值不算，避免每加一个测试都要改基线。
 *
 * 数字只能往小改。多了必须删代码；少了要把基线和名单一起降下来，免得以后又能涨回去。
 */
object LegacyStackFreeze {

  final case class FileHit(path: String, line: Int)

  final case class Drift(added: List[FileHit], removed: List[String]) {
    def unchanged: Boolean = added.isEmpty && removed.isEmpty
  }

  /** 旧栈区域以外的 Slick 文件数。现在应为 0。 */
  val SlickOutsideBaseline: Int = 0

  /** 产品代码里使用 HyLogger 的文件数。 */
  val HyLoggerBaseline: Int = 53

  /**
   * 允许继续出现 `slick.` 的文件。
   * 只保留现状，不往这里加新表或新查询。
   */
  val slickLegacyArea: Set[String] = Set(
    "jam_self/conf/bot.conf",
    "jam_self/src/main/scala/o/lartifa/jam/database/BlocksSql.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/Memory.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/MessageRecordsTable.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/PluginsTable.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/Tables.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/VariablesTable.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/WebPicturesTable.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/schema/schema.scala",
    "jam_self/src/test/scala/code_generator/CodeGen.scala",
  )

  /** 旧栈区域以外、目前允许的 Slick 文件。空名单表示一个都不能有。 */
  val slickOutsideBaselineFiles: Set[String] = Set.empty

  /** 目前使用 HyLogger 的产品代码。少了一个就从这里删掉，并改小 [[HyLoggerBaseline]]。 */
  val hyLoggerBaselineFiles: Set[String] = Set(
    "jam_self/src/main/scala/o/lartifa/jam/Bootloader.scala",
    "jam_self/src/main/scala/o/lartifa/jam/backend/MiraiBackend.scala",
    "jam_self/src/main/scala/o/lartifa/jam/backend/StubOneBotBackend.scala",
    "jam_self/src/main/scala/o/lartifa/jam/bionic/BehaviorInitializer.scala",
    "jam_self/src/main/scala/o/lartifa/jam/bionic/BiochronometerParser.scala",
    "jam_self/src/main/scala/o/lartifa/jam/common/util/LoggerFactory.scala",
    "jam_self/src/main/scala/o/lartifa/jam/common/util/MasterUtil.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/CoolQQLoader.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/PostHandleTaskInitializer.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/PreHandleTaskInitializer.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/QEventListener.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/QMessageListener.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/SystemEventListener.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/asking/Question.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/handle/SSDLRuleRunner.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/package.scala",
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/listener/prehandle/FlipsRepeatedImage.scala",
    "jam_self/src/main/scala/o/lartifa/jam/database/Memory.scala",
    "jam_self/src/main/scala/o/lartifa/jam/engine/JamLoader.scala",
    "jam_self/src/main/scala/o/lartifa/jam/engine/RemoteSXDLClient.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/BotScheduleTicker.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/ChatCurrentImages.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/ChatFallbackService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMChatConfig.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMChatSessionGate.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMDreamService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMThinkGate.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMVisionGate.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMWebSearchGate.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/PersonaFactsSync.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/net_sense/NetSenseMemoryService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/preference/PreferenceMemoryService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/social/SocialMemoryService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/topic_card/DreamTopicPickService.scala",
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/topic_card/TopicCardMemoryEngine.scala",
    "jam_self/src/main/scala/o/lartifa/jam/model/commands/IgnoreError.scala",
    "jam_self/src/main/scala/o/lartifa/jam/model/commands/SendMessage.scala",
    "jam_self/src/main/scala/o/lartifa/jam/model/tasks/JamCronTask.scala",
    "jam_self/src/main/scala/o/lartifa/jam/model/tasks/SimpleTask.scala",
    "jam_self/src/main/scala/o/lartifa/jam/onebot/OneBotInbound.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/JamPluginLoader.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/filppic/FFMpegGifFlipper.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/filppic/MessageImageUtil.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/filppic/QQImg.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/lambda/runner/ScriptRunner.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/picbot/FetchAndSendPic.scala",
    "jam_self/src/main/scala/o/lartifa/jam/plugins/picbot/FetchPictureTask.scala",
    "jam_self/src/main/scala/o/lartifa/jam/pool/CronTaskPool.scala",
    "jam_self/src/main/scala/o/lartifa/jam/pool/JamContext.scala",
    "jam_self/src/main/scala/o/lartifa/jam/pool/StepPool.scala",
    "plugins/cool_apis/src/main/scala/jam/plugins/cool/apis/commands/AntiMotivationalQuotes.scala",
    "plugins/cool_apis/src/main/scala/jam/plugins/cool/apis/commands/RainbowFart.scala",
    "plugins/cool_apis/src/main/scala/jam/plugins/cool/apis/commands/WhatTheWeather.scala",
  )

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).find { dir =>
      Files.isRegularFile(dir.resolve("build.sbt")) && Files.isDirectory(dir.resolve("jam_self"))
    }.getOrElse {
      throw new IllegalStateException(s"找不到仓库根目录，从 $start 往上没有同时包含 build.sbt 和 jam_self 的目录")
    }
  }

  /** 注释之外第一次出现 `slick.` 的行号。字符串里的也算。`hashComments` 用于 HOCON 的 `#` 注释。 */
  def slickLine(source: String, hashComments: Boolean = false): Option[Int] =
    firstLine(source, List(slickToken), hashComments)

  /** 注释之外第一次出现 HyLogger 用法的行号。 */
  def hyLoggerLine(source: String): Option[Int] =
    firstLine(source, hyTokens, hashComments = false)

  def drift(actual: List[FileHit], baseline: Set[String]): Drift = {
    val paths = actual.iterator.map(_.path).toSet
    val added = actual.filterNot(hit => baseline.contains(hit.path)).sortBy(_.path)
    val removed = (baseline -- paths).toList.sorted
    Drift(added, removed)
  }

  def explainSlick(drift: Drift, baselineCount: Int = SlickOutsideBaseline): String =
    explain(
      title = "Slick（旧栈区域以外）",
      fixAdded =
        """请删掉新增的 slick. 引用。
          |新的数据库访问用 zio-blocks-sql（BlocksSql.sharedTransactor）。
          |slickOutsideBaseline 只能往小改。不要把新文件补进 slickLegacyArea 或 slickOutsideBaselineFiles。""".stripMargin,
      baselineName = "slickOutsideBaseline",
      listName = "slickOutsideBaselineFiles",
      drift = drift,
      baselineCount = baselineCount,
    )

  def explainHyLogger(drift: Drift, baselineCount: Int = HyLoggerBaseline): String =
    explain(
      title = "HyLogger",
      fixAdded =
        """请删掉新增的 cc.moecraft.logger 或 JamContext.loggerFactory。
          |新日志用 ZIO.logInfo 或 ZIO.logWarning（one_bot_runtime 已接 zio-logging，会进 logback）。
          |hyLoggerBaseline 只能往小改。不要把新文件补进 hyLoggerBaselineFiles。""".stripMargin,
      baselineName = "hyLoggerBaseline",
      listName = "hyLoggerBaselineFiles",
      drift = drift,
      baselineCount = baselineCount,
    )

  /** 旧栈区域里的文件必须还在，并且真的含有 `slick.`。迁走之后从名单删掉。 */
  def legacyAreaProblems(root: Path): List[String] =
    slickLegacyArea.toList.sorted.flatMap { rel =>
      val path = root.resolve(rel)
      if (!Files.isRegularFile(path)) {
        Some(s"$rel 已经不在仓库里。请从 slickLegacyArea 去掉。")
      } else {
        val source = Files.readString(path, StandardCharsets.UTF_8)
        val hashComments = rel.endsWith(".conf")
        if (slickLine(source, hashComments).isEmpty) {
          Some(s"$rel 里已经没有 slick.。请从 slickLegacyArea 去掉，免得这份名单把空文件也当成旧栈。")
        } else None
      }
    }

  def slickOutside(root: Path): List[FileHit] =
    slickCandidates(root).flatMap { path =>
      val rel = relative(root, path)
      if (slickLegacyArea.contains(rel) || selfFile(path)) Nil
      else {
        val source = Files.readString(path, StandardCharsets.UTF_8)
        slickLine(source, hashComments = rel.endsWith(".conf")).map(line => FileHit(rel, line))
      }
    }.sortBy(_.path)

  def hyLoggerFiles(root: Path): List[FileHit] = {
    val bases = List(
      root.resolve("jam_self/src/main/scala"),
      root.resolve("one_bot_runtime/src/main/scala"),
      root.resolve("jam_utils/src/main/scala"),
      root.resolve("plugins"),
    )
    bases.filter(Files.isDirectory(_)).flatMap { base =>
      scalaFiles(base).flatMap { path =>
        val rel = relative(root, path)
        if (!rel.contains("/src/main/scala/") || selfFile(path)) Nil
        else {
          val source = Files.readString(path, StandardCharsets.UTF_8)
          hyLoggerLine(source).map(line => FileHit(rel, line))
        }
      }
    }.sortBy(_.path)
  }

  private val slickToken: Pattern = Pattern.compile("(?<![A-Za-z0-9_])slick\\.")
  private val hyTokens: List[Pattern] = List(
    Pattern.compile("cc\\.moecraft\\.logger"),
    Pattern.compile("(?<![A-Za-z0-9_])loggerFactory(?![A-Za-z0-9_])"),
  )
  private val selfNames: Set[String] = Set("LegacyStackFreeze.scala", "LegacyStackFreezeSpec.scala")

  private def explain(
    title: String,
    fixAdded: String,
    baselineName: String,
    listName: String,
    drift: Drift,
    baselineCount: Int,
  ): String = {
    val actual = baselineCount - drift.removed.size + drift.added.size
    val head =
      if (drift.added.nonEmpty && drift.removed.isEmpty) {
        s"${title} 从 ${baselineCount} 个文件涨到 ${actual} 个。"
      } else if (drift.added.isEmpty && drift.removed.nonEmpty) {
        s"${title} 从 ${baselineCount} 个文件降到 ${actual} 个。"
      } else {
        s"${title} 对不上：基线 ${baselineCount} 个文件，现在 ${actual} 个，文件有增有减。"
      }
    val addedText =
      if (drift.added.isEmpty) ""
      else {
        val lines = drift.added.map(hit => s"- ${hit.path}:${hit.line}").mkString("\n")
        s"""$fixAdded
           |新增：
           |$lines""".stripMargin
      }
    val removedText =
      if (drift.removed.isEmpty) ""
      else {
        val lines = drift.removed.map(path => s"- $path").mkString("\n")
        s"""请把 ${baselineName} 改成 ${actual}，并从 ${listName} 去掉下面这些文件，免得以后又能涨回去。
           |$lines""".stripMargin
      }
    List(head, addedText, removedText).filter(_.nonEmpty).mkString("\n")
  }

  private def firstLine(source: String, patterns: List[Pattern], hashComments: Boolean): Option[Int] = {
    val mask = commentMask(source, hashComments)
    val indexes = patterns.flatMap(pattern => firstMatch(source, pattern, mask))
    if (indexes.isEmpty) None else Some(lineOf(source, indexes.min))
  }

  private def firstMatch(source: String, pattern: Pattern, mask: Array[Boolean]): Option[Int] = {
    val matcher = pattern.matcher(source)
    var found = Option.empty[Int]
    while (found.isEmpty && matcher.find()) {
      val start = matcher.start()
      if (start < mask.length && !mask(start)) found = Some(start)
    }
    found
  }

  private def commentMask(source: String, hashComments: Boolean): Array[Boolean] = {
    val n = source.length
    val mask = new Array[Boolean](n)
    var i = 0
    while (i < n) {
      if (source.startsWith("\"\"\"", i)) {
        val end = source.indexOf("\"\"\"", i + 3)
        i = if (end < 0) n else end + 3
      } else if (source.charAt(i) == '"') {
        i = skipQuoted(source, i, '"')
      } else if (source.charAt(i) == '\'') {
        i = skipQuoted(source, i, '\'')
      } else if (source.startsWith("//", i) || (hashComments && source.charAt(i) == '#')) {
        val nl = source.indexOf('\n', i)
        val end = if (nl < 0) n else nl
        var k = i
        while (k < end) {
          mask(k) = true
          k += 1
        }
        i = end
      } else if (source.startsWith("/*", i)) {
        val close = source.indexOf("*/", i + 2)
        val end = if (close < 0) n else close + 2
        var k = i
        while (k < end) {
          mask(k) = true
          k += 1
        }
        i = end
      } else {
        i += 1
      }
    }
    mask
  }

  private def skipQuoted(source: String, start: Int, quote: Char): Int = {
    val n = source.length
    var j = start + 1
    while (j < n) {
      if (source.charAt(j) == '\\') j += 2
      else if (source.charAt(j) == quote) return j + 1
      else j += 1
    }
    n
  }

  private def lineOf(source: String, index: Int): Int = {
    var n = 1
    var i = 0
    val stop = Math.min(index, source.length)
    while (i < stop) {
      if (source.charAt(i) == '\n') n += 1
      i += 1
    }
    n
  }

  private def slickCandidates(root: Path): List[Path] = {
    val trees = List(
      root.resolve("jam_self/src"),
      root.resolve("one_bot_runtime/src"),
      root.resolve("jam_utils/src"),
      root.resolve("plugins"),
      root.resolve("project"),
      root.resolve("jam_self/conf"),
    )
    val walked = trees.filter(Files.isDirectory(_)).flatMap(filesUnder)
    val sbt = List(root.resolve("build.sbt"), root.resolve("project/plugins.sbt")).filter(Files.isRegularFile(_))
    (walked ++ sbt).distinct
  }

  private def filesUnder(base: Path): List[Path] =
    scalaFiles(base) ++ configFiles(base)

  private def scalaFiles(base: Path): List[Path] = walk(base, name => name.endsWith(".scala") || name.endsWith(".sbt"))

  private def configFiles(base: Path): List[Path] = walk(base, _.endsWith(".conf"))

  private def walk(base: Path, accept: String => Boolean): List[Path] = {
    if (!Files.isDirectory(base)) Nil
    else {
      val stream = Files.walk(base)
      try {
        stream.iterator().asScala.filter { path =>
          Files.isRegularFile(path) && accept(path.getFileName.toString) && !skipped(path)
        }.toList
      } finally stream.close()
    }
  }

  private def skipped(path: Path): Boolean =
    path.iterator().asScala.exists { part =>
      val name = part.toString
      name == "target" || name == ".git" || name == ".bsp" || name == ".idea" || name == "node_modules"
    }

  private def selfFile(path: Path): Boolean = selfNames.contains(path.getFileName.toString)

  private def relative(root: Path, path: Path): String =
    root.relativize(path).toString.replace('\\', '/')
}
