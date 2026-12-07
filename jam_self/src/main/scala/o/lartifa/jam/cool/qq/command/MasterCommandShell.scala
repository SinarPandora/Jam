package o.lartifa.jam.cool.qq.command

import o.lartifa.jam.cool.qq.command.base.{
  MasterEverywhereCommand,
  PublicCommandResult,
  PublicEverywhereCommand,
}
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.{Cause, Task, ZIO}

/**
 * jam_self 自有指令壳：解析前缀、分发主人指令与公开指令（#41：ZIO）。
 *
 * Author: sinar
 * 2026/11/28
 */
object MasterCommandShell {

  val DefaultPrefixes: Seq[String] = Seq("！", "!")

  /** 未命中或主人指令：消息继续走 SXDL / 闲聊 */
  sealed trait HandleResult
  case object Continue extends HandleResult

  /**
   * 公开指令已处理：先入库，再跑 afterRecord（可发长回复），不再进 SXDL / 闲聊。
   *
   * @param immediateReply 非空时先由壳 respond（用法提示等短句）
   * @param afterRecord    消息入库后的后续动作
   */
  final case class Consume(
    immediateReply: String,
    afterRecord: ChatMessage => Task[Unit],
  ) extends HandleResult

  @volatile private var prefixes: Seq[String] = DefaultPrefixes
  @volatile private var commandsByName: Map[String, MasterEverywhereCommand] = Map.empty
  @volatile private var publicByName: Map[String, PublicEverywhereCommand] = Map.empty

  def register(
    commands: Seq[MasterEverywhereCommand],
    publicCommands: Seq[PublicEverywhereCommand] = Nil,
    commandPrefixes: Seq[String] = DefaultPrefixes,
  ): Unit = {
    prefixes = commandPrefixes
    commandsByName = commands.flatMap { cmd =>
      cmd.names.map(_.toLowerCase -> cmd)
    }.toMap
    publicByName = publicCommands.flatMap { cmd =>
      cmd.names.map(_.toLowerCase -> cmd)
    }.toMap
  }

  def clear(): Unit = {
    commandsByName = Map.empty
    publicByName = Map.empty
  }

  /**
   * 尝试解析并执行指令。
   * @return Continue = 继续消息管线；Consume = 公开指令已接管
   */
  def handleZIO(chat: ChatMessage): Task[HandleResult] =
    parse(chat.message, prefixes) match {
      case None => ZIO.succeed(Continue)
      case Some(ParsedCommand(name, args)) =>
        publicByName.get(name) match {
          case Some(cmd) =>
            cmd.run(chat, name, args).map {
              case PublicCommandResult.ReplyNow(text) =>
                Consume(
                  immediateReply = Option(text).map(_.trim).filter(_.nonEmpty).getOrElse(""),
                  afterRecord = _ => ZIO.unit,
                )
              case PublicCommandResult.AfterRecord(run) =>
                Consume(immediateReply = "", afterRecord = run)
            }.catchAll { err =>
              ZIO.logErrorCause("公开指令执行失败", Cause.fail(err)).as(
                Consume(immediateReply = "", afterRecord = _ => ZIO.unit),
              )
            }
          case None =>
            commandsByName.get(name) match {
              case None => ZIO.succeed(Continue)
              case Some(cmd) =>
                cmd.runZIO(chat, name, args).flatMap { out =>
                  ZIO.attempt {
                    if (out != null && out.nonEmpty) {
                      chat.respond(out)
                    }
                  }
                }.catchAll { err =>
                  ZIO.logErrorCause("指令执行失败", Cause.fail(err))
                }.as(Continue)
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
