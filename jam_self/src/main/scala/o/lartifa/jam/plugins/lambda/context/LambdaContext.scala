package o.lartifa.jam.plugins.lambda.context

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.cool.qq.listener.base.ExitCodes
import o.lartifa.jam.cool.qq.listener.base.ExitCodes.ExitCode
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.model.behaviors.Breakable
import o.lartifa.jam.pool.JamContext

import java.time.LocalDateTime

/**
 * Lambda 上下文
 *
 * Author: sinar
 * 2021/11/11 23:35
 */
class LambdaContext(cmdCtx: CommandExecuteContext) extends Breakable {
  /**
   * 修改退出码
   *
   * @param code 退出码
   */
  def setExitCode(code: ExitCode): Unit = this.cmdCtx.exitCode = code

  /**
   * 打断！
   *
   * @param code 退出码
   */
  def interrupt(code: ExitCode): Unit = break(code)(cmdCtx)

  /**
   * 打断！
   */
  def interrupt(): Unit = break(ExitCodes.Break)(cmdCtx)

  /**
   * 获取当前群最近 `hours` 小时内发过真人消息的发送者 QQ 集合（非群聊返回空集）。
   */
  def recentGroupHumanSpeakers(hours: Int): java.util.Set[java.lang.Long] =
    cmdCtx.chatInfo match {
      case ChatInfo(MessageType.GROUP, groupId) =>
        recentGroupHumanSpeakersForGroup(groupId, hours)
      case _ =>
        java.util.Collections.emptySet()
    }

  /**
   * 获取指定群最近 `hours` 小时内发过真人消息的发送者 QQ 集合。
   */
  def recentGroupHumanSpeakersForGroup(groupId: Long, hours: Int): java.util.Set[java.lang.Long] =
    if (groupId <= 0L) java.util.Collections.emptySet()
    else {
      val safeHours = math.max(1, hours)
      val since = LocalDateTime.now().minusHours(safeHours.toLong)
      val ids = JamContext.runZIO(cmdCtx.msgRecords.recentGroupHumanSpeakers(groupId, since))
      val result = new java.util.HashSet[java.lang.Long]()
      ids.foreach(id => result.add(java.lang.Long.valueOf(id)))
      result
    }
}
