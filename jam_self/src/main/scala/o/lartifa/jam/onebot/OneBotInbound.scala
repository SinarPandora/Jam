package o.lartifa.jam.onebot

import o.lartifa.jam.onebot.domain.{ChatMessage, NoticeEvent, RequestEvent, UnhandledNotice}
import o.lartifa.jam.onebot.protocol.api.OutboundGateway
import o.lartifa.jam.onebot.protocol.event.*
import o.lartifa.jam.cool.qq.command.MasterCommandShell
import o.lartifa.jam.cool.qq.listener.{QEventListener, QMessageListener, SystemEventListener}
import o.lartifa.jam.pool.JamContext
import zio.{Cause, Fiber, Task, ZIO}

/**
 * 启动自有入站 Server：message / notice / request / meta 走领域管道；
 * 消息热路径每条 fork Fiber，HTTP 仍快速 204（#41）。
 *
 * Author: sinar
 * 2026/11/26
 */
object OneBotInbound {
  @volatile private var fiberOpt: Option[Fiber.Runtime[Throwable, Nothing]] = None

  /** 消息热路径处理器（清醒 / 睡眠可切换）。 */
  @volatile private var messageHandler: ChatMessage => Task[Unit] =
    (chat: ChatMessage) => QMessageListener.listenEventMessage(chat)

  def setMessageHandler(handler: ChatMessage => Task[Unit]): Unit =
    messageHandler = handler

  def resetMessageHandler(): Unit =
    messageHandler = (chat: ChatMessage) => QMessageListener.listenEventMessage(chat)

  def start(bot: JamBot, port: Int, outbound: OutboundGateway): Unit = {
    stop()
    JamContext.outbound.set(outbound)
    val fiber = EventInboundServer.start(
      port,
      data => dispatch(bot, outbound, data),
    )
    fiberOpt = Some(fiber)
  }

  private def dispatch(bot: JamBot, outbound: OutboundGateway, data: String): Unit = {
    MessageEventCodec.tryDecode(data, outbound) match {
      case Some(chat) =>
        // 快速返回 204：每条消息独立 Fiber
        JamContext.forkDaemonZIO {
          (MasterCommandShell.handleZIO(chat) *> messageHandler(chat)).catchAll { err =>
            ZIO.logErrorCause("消息热路径执行失败", Cause.fail(err))
          }
        }
        ()
      case None =>
        NoticeEventCodec.tryDecode(data) match {
          case Some(_: UnhandledNotice) =>
            ()
          case Some(notice) =>
            if (shouldDispatchNotice(bot, notice)) {
              JamContext.forkDaemonZIO {
                QEventListener.handleNoticeEventZIO(notice).catchAll { err =>
                  ZIO.logErrorCause("通知热路径执行失败", Cause.fail(err))
                }
              }
              ()
            }
          case None =>
            RequestEventCodec.tryDecode(data, outbound) match {
              case Some(request) =>
                JamContext.forkDaemonZIO {
                  ZIO.attempt(SystemEventListener.handleRequestEvent(request)).catchAll { err =>
                    ZIO.logErrorCause("请求热路径执行失败", Cause.fail(err))
                  }
                }
                ()
              case None =>
                MetaEventCodec.tryDecode(data) match {
                  case Some(meta) =>
                    SystemEventListener.handleMetaEvent(meta)
                  case None =>
                    JamContext.loggerFactory.get()
                      .getLogger(OneBotInbound.getClass)
                      .debug(s"忽略未识别入站事件：${data.take(120)}")
                }
            }
        }
    }
  }

  private def shouldDispatchNotice(bot: JamBot, notice: NoticeEvent): Boolean = {
    val enabled = bot.multiAccountOptimizations
    val identifier = notice match {
      case g: o.lartifa.jam.onebot.domain.GroupPokeNotice           => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.GroupMemberIncreaseNotice => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.GroupMemberDecreaseNotice => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.GroupMemberKickNotice     => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.SelfKickedNotice          => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.GroupRecallNotice         => g.groupId.toString
      case g: o.lartifa.jam.onebot.domain.GroupFileUploadNotice     => g.groupId.toString
      case f: o.lartifa.jam.onebot.domain.FriendPokeNotice          => f.userId.toString
      case f: o.lartifa.jam.onebot.domain.FriendRecallNotice        => f.userId.toString
      case _: UnhandledNotice                                       => return false
    }
    val kind = notice match {
      case _: o.lartifa.jam.onebot.domain.GroupPokeNotice           => "group_poke"
      case _: o.lartifa.jam.onebot.domain.FriendPokeNotice          => "friend_poke"
      case _: o.lartifa.jam.onebot.domain.GroupMemberIncreaseNotice => "group_inc"
      case _: o.lartifa.jam.onebot.domain.GroupMemberDecreaseNotice => "group_dec"
      case _: o.lartifa.jam.onebot.domain.GroupMemberKickNotice     => "group_kick"
      case _: o.lartifa.jam.onebot.domain.SelfKickedNotice          => "kick_me"
      case _: o.lartifa.jam.onebot.domain.GroupRecallNotice         => "group_recall"
      case _: o.lartifa.jam.onebot.domain.FriendRecallNotice        => "friend_recall"
      case _: o.lartifa.jam.onebot.domain.GroupFileUploadNotice     => "group_upload"
      case _: UnhandledNotice                                       => "unhandled"
    }
    EventDeduper.isNew(kind, identifier, notice.contentKey, notice.time, enabled)
  }

  def stop(): Unit = {
    fiberOpt.foreach { fiber =>
      JamContext.runZIO(fiber.interrupt)
    }
    fiberOpt = None
  }

  def blockUntilStopped(): Unit = {
    fiberOpt.foreach { fiber =>
      JamContext.runZIO(fiber.join)
    }
  }
}
