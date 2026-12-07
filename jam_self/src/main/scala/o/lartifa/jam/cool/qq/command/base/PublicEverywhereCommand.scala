package o.lartifa.jam.cool.qq.command.base

import o.lartifa.jam.onebot.domain.ChatMessage
import zio.Task

/**
 * 群内人人可用的 bang 指令（不查主人名单）。
 * 命中后由指令壳吞掉后续 SXDL / 闲聊，避免同一句再被普通回复接走。
 *
 * Author: sinar
 * 2026/12/7
 */
abstract class PublicEverywhereCommand(nameParts: String*) extends MasterCommand {

  /** 指令名 + 别名（注册用） */
  val names: Seq[String] = nameParts.toSeq

  /**
   * 指令操作
   *
   * @param chat    消息
   * @param command 命中的指令名（小写）
   * @param args    参数
   */
  def run(chat: ChatMessage, command: String, args: List[String]): Task[PublicCommandResult]
}

/** 公开指令的两种收口：立刻回一句短话，或等消息入库后再跑长流程。 */
sealed trait PublicCommandResult

object PublicCommandResult {

  /** 立刻 respond（用法提示等）；不再跑入库后动作 */
  final case class ReplyNow(text: String) extends PublicCommandResult

  /** 消息入库后再执行（例如调大模型）；壳本身不再 respond */
  final case class AfterRecord(run: ChatMessage => Task[Unit]) extends PublicCommandResult
}
