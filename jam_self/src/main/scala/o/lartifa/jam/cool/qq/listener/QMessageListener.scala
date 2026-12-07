package o.lartifa.jam.cool.qq.listener

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.config.{JamConfig, PluginConfig}
import o.lartifa.jam.common.util.{MasterUtil, TriBoolValue}
import o.lartifa.jam.cool.qq.listener.BanList.isAllowed
import o.lartifa.jam.cool.qq.listener.asking.Questioner
import o.lartifa.jam.cool.qq.listener.base.ExitCodes
import o.lartifa.jam.cool.qq.listener.handle.SSDLRuleRunner
import o.lartifa.jam.cool.qq.listener.interactive.InteractiveSessionListener
import o.lartifa.jam.cool.qq.listener.posthandle.PostHandleTask
import o.lartifa.jam.cool.qq.listener.prehandle.PreHandleTask
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.pool.{JamContext, MessagePool}
import zio.{Cause, Task, ZIO}

import java.security.SecureRandom
import scala.annotation.tailrec

/**
 * 消息监听器（#41：热路径返回 ZIO；由入站每消息 fork）
 *
 * Author: sinar
 * 2020/9/18 18:39
 */
object QMessageListener {

  private val logger: HyLogger = JamContext.loggerFactory.get().getLogger(QMessageListener.getClass)

  private val messageRecorder: MessagePool = JamContext.messagePool
  private var preHandleTasks: List[PreHandleTask] = PreHandleTaskInitializer.tasks
  private var postHandleTasks: List[PostHandleTask] = PostHandleTaskInitializer.tasks

  private var willResponse: () => Boolean = createFrequencyFunc(JamConfig.config.responseFrequency)

  /**
   * 监听消息（ZIO 管道）
   */
  def listenEventMessage(eventMessage: ChatMessage): Task[Unit] = {
    if (JamContext.initLock.get() || !isAllowed(eventMessage)) {
      ZIO.unit
    } else {
      for {
        // 转发先展开，再入库 / 匹配 / 闲聊，历史里才有正文
        expanded <- ForwardMessageExpand.expandIfNeeded(eventMessage)
        recorded <- recordMessage(expanded)
        afterInteractive <-
          if (recorded) InteractiveSessionListener.blockAndInactiveIfExist(expanded)
          else ZIO.succeed(false)
        afterQuestion <-
          if (afterInteractive) Questioner.tryAnswerer(expanded)
          else ZIO.succeed(false)
        _ <- if (afterQuestion) processMessage(expanded) else ZIO.unit
      } yield ()
    }
  }

  /**
   * 公开 bang 指令：只展开入库，然后跑指令后续（不再进 SXDL / 闲聊）。
   */
  def recordAndThen(
    eventMessage: ChatMessage,
    afterRecord: ChatMessage => Task[Unit],
  ): Task[Unit] = {
    if (JamContext.initLock.get() || !isAllowed(eventMessage)) {
      ZIO.unit
    } else {
      for {
        expanded <- ForwardMessageExpand.expandIfNeeded(eventMessage)
        recorded <- recordMessage(expanded)
        _ <- if (recorded) afterRecord(expanded) else ZIO.unit
      } yield ()
    }
  }

  def processMessage(eventMessage: ChatMessage): Task[Unit] =
    if (!willResponse()) ZIO.unit
    else {
      preHandleMessage(eventMessage).flatMap {
        case true =>
          SSDLRuleRunner.executeIfFound(eventMessage).flatMap(ctx => postHandleMessage(eventMessage, ctx))
        case false => ZIO.unit
      }
    }

  def recordMessage(eventMessage: ChatMessage): Task[Boolean] =
    messageRecorder.recordMessage(eventMessage).catchAll { error =>
      ZIO.logErrorCause("记录消息失败", Cause.fail(error)).as(false)
    }.map { isRecordSuccess =>
      if (!isRecordSuccess) {
        MasterUtil.notifyMaster(s"%s，记忆系统出现问题，无法记录消息历史，消息内容为：${eventMessage.message}")
        MasterUtil.notifyMaster(s"这将导致消息无法被正确回复，Bot即将关闭...")
        sys.exit(1)
      }
      true
    }

  def preHandleMessage(eventMessage: ChatMessage): Task[Boolean] = {
    val run =
      if (PluginConfig.config.preHandle.runTaskAsync) {
        ZIO.foreachPar(preHandleTasks)(_.execute(eventMessage)).map(_.forall(identity))
      } else {
        ZIO.foreach(preHandleTasks)(_.execute(eventMessage)).map(_.forall(identity))
      }
    run.catchAll { err =>
      ZIO.logErrorCause("前置任务执行出错，将直接执行 SSDL", Cause.fail(err)).as(true)
    }
  }

  @tailrec def postHandleMessage(eventMessage: ChatMessage, contextOpt: Option[CommandExecuteContext]): Task[Unit] = {
    if (contextOpt.isDefined && contextOpt.get.exitCode == ExitCodes.AsUnMatched) {
      postHandleMessage(eventMessage, None)
    } else {
      val tasks = postHandleTasks.filter(it => it.handleOnProcessed == TriBoolValue.Both ||
        ((it.handleOnProcessed == TriBoolValue.True) == contextOpt.isDefined))
      if (tasks.isEmpty) ZIO.unit
      else {
        val run =
          if (PluginConfig.config.postHandle.runTaskAsync) {
            ZIO.foreachPar(tasks)(_.execute(eventMessage, contextOpt)).unit
          } else {
            ZIO.foreach(tasks)(_.execute(eventMessage, contextOpt)).unit
          }
        run.catchAll { err =>
          ZIO.logErrorCause("后置任务执行出错", Cause.fail(err))
        }
      }
    }
  }

  def adjustFrequency(frequency: Int): Unit = {
    this.willResponse = createFrequencyFunc(frequency)
  }

  def reloadPreHandleTasks(): Unit = {
    this.preHandleTasks = PreHandleTaskInitializer.tasks
  }

  def reloadPostHandleTasks(): Unit = {
    this.postHandleTasks = PostHandleTaskInitializer.tasks
  }

  private def createFrequencyFunc(frequency: Int): () => Boolean = {
    if (frequency == 100) () => true
    else {
      val random = new SecureRandom()
      () => {
        val will = random.nextInt(100) < frequency
        if (!will) logger.debug("受回复几率影响，消息被忽略")
        will
      }
    }
  }
}
