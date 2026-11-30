package o.lartifa.jam.plugins.push.command

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.ShellLikeCommand
import o.lartifa.jam.pool.StepPool

import scala.concurrent.{ExecutionContext, Future}

/**
 * 源推送综合指令
 *
 * Author: sinar
 * 2022/6/10 01:06
 */
object SourcePushAllInOneCommand extends ShellLikeCommand(".订阅", "。订阅") {
  override def execute(args: List[String])(implicit context: CommandExecuteContext, exec: ExecutionContext): Future[Unit] =
    args match {
      case Nil =>
        StepPool.taskToFuture(ListSubscriptionsInChat.execute()).map(_ => ())
      case "列表" :: _ =>
        StepPool.taskToFuture(ListSubscriptionsInChat.execute()).map(_ => ())
      case cmd :: sourceType :: sourceIdentity :: _ =>
        for {
          _ <- context.tempVars.updateOrElseSet("sourceType", sourceType)
          _ <- context.tempVars.updateOrElseSet("sourceIdentity", sourceIdentity)
          _ <- cmd match {
            case "添加" => StepPool.taskToFuture(CreateSubscription.execute())
            case "删除" => StepPool.taskToFuture(DeleteSubscription.execute())
            case "暂停" | "恢复" =>
              context.tempVars.updateOrElseSet("isPaused", (cmd == "暂停").toString).flatMap { _ =>
                StepPool.taskToFuture(PauseOrResumeSubscription.execute())
              }
            case _ =>
              Future.successful(reply("指令不正确，请发送 .订阅 帮助 查看操作提示"))
          }
        } yield ()
      case _ =>
        reply("指令格式不正确，请发送 .订阅 帮助 查看操作提示")
        Future.unit
    }

  override def help()(implicit context: CommandExecuteContext, exec: ExecutionContext): Future[Unit] = Future {
    reply(
      """[帮助] 源订阅指令
        |添加订阅源（如 B站动态，微博）
        |当订阅源更新时，bot 会将内容转发到当前聊天
        |-----------------------------
        |当前支持的订阅源：
        |B站动态：标识为 UID
        |-----------------------------
        |订阅源查看：
        |.订阅 列表
        |
        |订阅源操作：
        |.订阅 添加 <订阅源> <标识>
        |.订阅 删除 <订阅源> <标识>
        |.订阅 暂停 <订阅源> <标识>
        |.订阅 恢复 <订阅源> <标识>
        |-----------------------------
        |举例：
        |.订阅 添加 B站动态 123456""".stripMargin,
    )
  }
}