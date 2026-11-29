package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.MasterEverywhereCommand
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

/**
 * jam_self 自有指令壳：解析前缀、分发 Master 指令（#41：ZIO）。
 *
 * Author: sinar
 * 2026/11/28
 */
object MasterCommandShell {

  val DefaultPrefixes: Seq[String] = Seq("！", "!")

  @volatile private var prefixes: Seq[String] = DefaultPrefixes
  @volatile private var commandsByName: Map[String, MasterEverywhereCommand] = Map.empty

  def register(
    commands: Seq[MasterEverywhereCommand],
    commandPrefixes: Seq[String] = DefaultPrefixes,
  ): Unit = {
    prefixes = commandPrefixes
    commandsByName = commands.flatMap { cmd =>
      cmd.names.map(_.toLowerCase -> cmd)
    }.toMap
  }

  def clear(): Unit = {
    commandsByName = Map.empty
  }

  /**
   * 尝试解析并执行指令（ZIO）。
   */
  def handleZIO(chat: ChatMessage): Task[Unit] =
    parse(chat.message, prefixes) match {
      case None => ZIO.unit
      case Some(ParsedCommand(name, args)) =>
        commandsByName.get(name) match {
          case None => ZIO.unit
          case Some(cmd) =>
            cmd.runZIO(chat, name, args).flatMap { out =>
              ZIO.attempt {
                if (out != null && out.nonEmpty) {
                  chat.respond(out)
                }
              }
            }.catchAll { err =>
              ZIO.succeed {
                Option(JamContext.loggerFactory.get()).foreach { factory =>
                  factory.getLogger(MasterCommandShell.getClass).error("指令执行失败", err)
                }
              }
            }
        }
    }

  /**
   * 兼容旧调用：恒 true（命中后仍进消息监听）。
   */
  def tryHandle(chat: ChatMessage): Boolean = true

  final case class ParsedCommand(name: String, args: List[String])

  def parse(raw: String, commandPrefixes: Seq[String] = prefixes): Option[ParsedCommand] = {
    var text = raw
    while (text.nonEmpty && Character.isWhitespace(text.charAt(0))) {
      text = text.substring(1)
    }
    val matchedPrefix = commandPrefixes.find(p => text.startsWith(p)).getOrElse {
      return None
    }
    text = text.substring(matchedPrefix.length)
    while (text.nonEmpty && Character.isWhitespace(text.charAt(0))) {
      text = text.substring(1)
    }
    if (text.isEmpty) return None

    val tokens = (text + " ;").split(" ").toList.dropRight(1)
    if (tokens.isEmpty || tokens.head.isEmpty) return None
    Some(ParsedCommand(tokens.head.toLowerCase, tokens.tail))
  }
}
