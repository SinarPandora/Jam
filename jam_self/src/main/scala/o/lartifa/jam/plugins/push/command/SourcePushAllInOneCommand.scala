package o.lartifa.jam.plugins.push.command

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.commands.ShellLikeCommand
import zio.{Task, ZIO}

/**
 * 源推送综合指令
 *
 * Author: sinar
 * 2022/6/10 01:06
 */
object SourcePushAllInOneCommand extends ShellLikeCommand(".订阅", "。订阅") {
  override def execute(args: List[String])(implicit context: CommandExecuteContext): Task[Unit] =
    args match {
      case Nil =>
        ListSubscriptionsInChat.execute().unit
      case "列表" :: _ =>
        ListSubscriptionsInChat.execute().unit
      case cmd :: sourceType :: sourceIdentity :: _ =>
        for {
          _ <- FutureBridge(context.tempVars.updateOrElseSet("sourceType", sourceType))
          _ <- FutureBridge(context.tempVars.updateOrElseSet("sourceIdentity", sourceIdentity))
          _ <- cmd match {
            case "添加" => CreateSubscription.execute()
            case "删除" => DeleteSubscription.execute()
            case "暂停" | "恢复" =>
              FutureBridge(context.tempVars.updateOrElseSet("isPaused", (cmd == "暂停").toString)) *>
                PauseOrResumeSubscription.execute()
            case _ =>
              ZIO.succeed(reply("指令不正确，请发送 .订阅 帮助 查看操作提示"))
          }
        } yield ()
      case _ =>
        ZIO.succeed {
          reply("指令格式不正确，请发送 .订阅 帮助 查看操作提示")
        }
    }

  override def help()(implicit context: CommandExecuteContext): Task[Unit] = ZIO.succeed {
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
