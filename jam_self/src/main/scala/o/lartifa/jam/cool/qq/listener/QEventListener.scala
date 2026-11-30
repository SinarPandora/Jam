package o.lartifa.jam.cool.qq.listener

import o.lartifa.jam.onebot.ZioRuntime
import cc.moecraft.logger.HyLogger
import cc.moecraft.logger.format.AnsiColor
import cn.hutool.core.date.StopWatch
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.cool.qq.listener.base.Break
import o.lartifa.jam.cool.qq.listener.event.*
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.onebot.domain.*
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import scala.concurrent.ExecutionContext
import scala.util.Random

/**
 * CQ 事件监听器（由 OneBotInbound 直喂领域 NoticeEvent）。
 *
 * Author: sinar
 * 2021/7/4 11:49
 */
object QEventListener {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(QEventListener.getClass)

  def handleNoticeEventZIO(event: NoticeEvent): Task[Unit] = {
    if (JamContext.initLock.get()) {
      ZIO.unit
    } else {
      toCqEvent(event) match {
        case Some(e) => handleEventZIO(e)
        case None    => ZIO.unit
      }
    }
  }

  /** #55：主体是自己的通知也进脚本（被禁言、被设管理等）。 */
  private[listener] def ignoreSelfNotice(event: NoticeEvent): Boolean =
    event match { case _ => false }

  private[listener] def toCqEvent(event: NoticeEvent): Option[CQEvent] =
    event match {
      case evt: FriendPokeNotice          => Some(PokeEvent(evt))
      case evt: GroupPokeNotice           => Some(PokeInGroupEvent(evt))
      case evt: GroupMemberIncreaseNotice => Some(MemberIncEvent(evt))
      case evt: GroupMemberDecreaseNotice => Some(MemberDecEvent(evt))
      case evt: GroupMemberKickNotice     => Some(MemberKickEvent(evt))
      case evt: SelfKickedNotice          => Some(SelfBeKickEvent(evt))
      case evt: FriendRecallNotice        => Some(PrivateRecallEvent(evt))
      case evt: GroupRecallNotice         => Some(GroupRecallEvent(evt))
      case evt: GroupFileUploadNotice     => Some(GroupFileUploadEvent(evt))
      case evt: GroupDisbandNotice        => Some(GroupDisbandEvent(evt))
      case evt: GroupAdminNotice if evt.subType.contains("unset") => Some(GroupAdminUnsetEvent(evt))
      case evt: GroupAdminNotice          => Some(GroupAdminSetEvent(evt))
      case evt: GroupBanNotice if evt.subType.contains("lift_ban") => Some(GroupLiftBanEvent(evt))
      case evt: GroupBanNotice            => Some(GroupBanEvent(evt))
      case evt: GroupCardNotice           => Some(GroupCardChangeEvent(evt))
      case evt: GroupEssenceNotice if evt.subType.contains("delete") => Some(GroupEssenceDeleteEvent(evt))
      case evt: GroupEssenceNotice        => Some(GroupEssenceAddEvent(evt))
      case evt: GroupTitleNotice          => Some(GroupTitleEvent(evt))
      case evt: GroupNameNotice           => Some(GroupNameEvent(evt))
      case evt: FriendAddNotice           => Some(FriendAddEvent(evt))
      case evt: ProfileLikeNotice         => Some(ProfileLikeEvent(evt))
      case evt: GroupEmojiLikeNotice      => Some(GroupEmojiLikeEvent(evt))
      case evt: InputStatusNotice         => Some(InputStatusEvent(evt))
      case evt: GrayTipNotice             => Some(GrayTipEvent(evt))
      case evt: OnlineFileNotice          => Some(OnlineFileEvent(evt))
      case evt: BotOfflineNotice          => Some(BotOfflineEvent(evt))
      case _: UnhandledNotice             => None
    }

  /** 兼容旧同步入口：fork 已在 Inbound 完成时勿再调；保留给测试/其他调用。 */
  def handleNoticeEvent(event: NoticeEvent): Unit =
    JamContext.forkDaemonZIO(handleNoticeEventZIO(event).unit)

  private def handleEventZIO(event: CQEvent): Task[Unit] = {
    implicit val context: CommandExecuteContext = CommandExecuteContext(event)
    context.tempVars._commandScopeParameters ++= event.data
    if (!BanList.isAllowed(event.chatInfo) || event.willNotResponse) {
      ZIO.unit
    } else {
      buildSearchPath(event.chatInfo).find(_.isMatched(event.name)) match {
        case Some(ContentMatcher(stepId, _, _, _)) =>
          val handleCost = new StopWatch()
          handleCost.start()
          val run: Task[Unit] =
            JamContext.stepPool.get().goto(stepId)(context, ZioRuntime.executionContext).catchAll {
              case break: Break =>
                ZIO.succeed(logger.log(s"事件捕获被打断，退出码为：${break.exitCode}"))
              case exception =>
                ZIO.succeed {
                  logger.error(exception)
                  MasterUtil.notifyMaster(s"%s，步骤${stepId}执行失败了，原因是：${exception.getMessage}")
                }
            }.map { _ =>
              handleCost.stop()
              val cost = handleCost.getTotalTimeSeconds
              if (cost < 1) logger.log(s"${AnsiColor.GREEN}事件${event.name}处理完毕！执行步骤ID：$stepId，耗时：小于1s")
              else logger.log(s"${AnsiColor.RED}事件${event.name}处理完毕！步骤ID：$stepId，耗时：${cost}s")
            }
          ZIO.logInfo(s"已捕获${event.name}事件，开始处理") *> run
        case None => ZIO.unit
      }
    }
  }

  private def buildSearchPath(chatInfo: ChatInfo): List[ContentMatcher] = {
    import EvtMatchers.*
    val customMatchers = custom.get().get(chatInfo.chatType).flatMap(_.get(chatInfo.chatId)).getOrElse(List.empty)
    val chatTypeScopeMatchers = (chatInfo.chatType match {
      case MessageType.PRIVATE => globalPrivate
      case MessageType.GROUP => globalGroup
    }).get()
    if (JamConfig.config.matchOutOfOrder) {
      Random.shuffle(customMatchers) ++ Random.shuffle(chatTypeScopeMatchers) ++ Random.shuffle(global.get())
    } else {
      customMatchers ++ chatTypeScopeMatchers ++ global.get()
    }
  }
}
