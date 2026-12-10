package o.lartifa.jam.llm

import com.typesafe.config.Config
import o.lartifa.jam.common.config.BotConfig
import o.lartifa.jam.common.exception.ParseFailException
import o.lartifa.jam.common.util.BetterConfig.*

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.util.Try

/**
 * LLMChatConfig 的人设/提示文件读取与 Focus 组解析（从 companion 外移压行数）。
 */
private[llm] object LLMChatConfigFiles {
  private val DefaultPersona: String =
    "你是群里的机器人，说话要像真人闲聊：短、口语、一次只接一个话题。不要用 markdown，不要列点，不要长篇大论。"

  /**
   * 优先读 `persona_file`（相对 jam_config.conf 所在目录，或绝对路径），
   * 方便长人设放在旁边的 txt 里，避免 HOCON 多行双引号炸解析。
   */
  private[llm] def resolvePersona(conf: Config, jamConfigPath: String = BotConfig.jamConfigFile): String =
    resolveTextFile(conf, "persona_file", "persona", DefaultPersona, jamConfigPath, "llm_chat.chat")

  /**
   * 读可选文本文件；允许空内容（如清空详细设定）。
   * 配置了路径但文件不存在仍报错。
   */
  private[llm] def resolveOptionalTextFile(
    conf: Config,
    fileKey: String,
    inlineKey: String,
    defaultText: String,
    jamConfigPath: String = BotConfig.jamConfigFile,
    scopePrefix: String = "llm_chat",
  ): String = {
    val fileRef = conf.getStringOrElse(fileKey, "").trim
    if (fileRef.nonEmpty) {
      val path = resolvePersonaPath(fileRef, jamConfigPath)
      if (!Files.isRegularFile(path)) {
        throw ParseFailException(s"$scopePrefix.$fileKey 不存在：$path")
      }
      Files.readString(path, StandardCharsets.UTF_8).trim
    } else {
      conf.getStringOrElse(inlineKey, defaultText)
    }
  }

  /**
   * 优先读文件（相对 jam_config.conf 所在目录，或绝对路径）。
   * `LLMChatConfig.reload` 在 `!R` 时调用，因此改文件后再加载即生效。
   */
  private[llm] def resolveTextFile(
    conf: Config,
    fileKey: String,
    inlineKey: String,
    defaultText: String,
    jamConfigPath: String = BotConfig.jamConfigFile,
    scopePrefix: String = "llm_chat",
  ): String = {
    val fileRef = conf.getStringOrElse(fileKey, "").trim
    if (fileRef.nonEmpty) {
      val path = resolvePersonaPath(fileRef, jamConfigPath)
      if (!Files.isRegularFile(path)) {
        throw ParseFailException(s"$scopePrefix.$fileKey 不存在：$path")
      }
      val text = Files.readString(path, StandardCharsets.UTF_8).trim
      if (text.isEmpty) throw ParseFailException(s"$scopePrefix.$fileKey 为空：$path")
      text
    } else {
      conf.getStringOrElse(inlineKey, defaultText)
    }
  }

  private[llm] def resolvePersonaPath(fileRef: String, jamConfigPath: String): Path = {
    val refPath = Paths.get(fileRef)
    if (refPath.isAbsolute) refPath.normalize()
    else {
      val base = Paths.get(jamConfigPath).toAbsolutePath.getParent
      if (base == null) refPath.toAbsolutePath.normalize()
      else base.resolve(fileRef).normalize()
    }
  }

  private[llm] def readFocusGroups(focus: Config): List[List[String]] = {
    import scala.jdk.CollectionConverters.*
    if (!focus.hasPath("groups")) Nil
    else
      focus
        .getList("groups")
        .asScala
        .toList
        .flatMap { v =>
          Try(v.unwrapped()).toOption.collect { case list: java.util.List[?] =>
            list.asScala.toList.map(_.toString.trim).filter(_.nonEmpty)
          }
        }
        .filter(_.sizeIs >= 2)
  }
}
