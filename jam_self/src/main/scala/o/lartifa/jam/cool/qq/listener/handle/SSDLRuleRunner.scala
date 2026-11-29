package o.lartifa.jam.cool.qq.listener.handle

import cc.moecraft.logger.HyLogger
import cc.moecraft.logger.format.AnsiColor
import cn.hutool.core.date.StopWatch
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.{FutureBridge, MasterUtil}
import o.lartifa.jam.cool.qq.listener.MsgMatchers
import o.lartifa.jam.cool.qq.listener.base.Break
import o.lartifa.jam.cool.qq.listener.fsm.FSMModeRouter
import o.lartifa.jam.cool.qq.listener.listenerCommonPool
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.onebot.domain.{ChatMessage, DiscussMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.pool.{JamContext, ThreadPools}
import zio.{Task, ZIO}

import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Random

/**
 * 全局消息解析器
 *
 * Author: sinar
 * 2020/1/2 22:20
 */
object SSDLRuleRunner {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(SSDLRuleRunner.getClass)

  /**
   * 搜索匹配的步骤并启动
   *
   * @param eventMessage 消息对象
   * @return 执行结果，若成功捕获并执行，则返回当次的指令上下文
   */
  def executeIfFound(eventMessage: ChatMessage): Task[Option[CommandExecuteContext]] =
    if (JamContext.initLock.get()) {
      ZIO.succeed(None)
    } else {
      val matchCost = new StopWatch()
      matchCost.start()
      val scanList = this.buildMatcherScanList(eventMessage)
      implicit val context: CommandExecuteContext = CommandExecuteContext(eventMessage)
      FSMModeRouter.forward(eventMessage).flatMap { continue =>
        if (continue) {
          findMatchedStep(eventMessage.message, scanList) match {
            case Some(matcher) =>
              val stepId = matcher.stepId
              val ssdlTask: Future[Unit] = JamContext.stepPool.get().goto(stepId)(context, ThreadPools.DEFAULT).recover {
                case break: Break =>
                  logger.log(s"SSDL 执行被打断，退出码为：${break.exitCode}")
                case exception =>
                  logger.error(exception)
                  MasterUtil.notifyMaster(s"%s，步骤${stepId}执行失败了，原因是：${exception.getMessage}")
              }.flatMap(_ => JamContext.messagePool.recordAPlaceholder(eventMessage, "已捕获并执行一次SSDL")).map(_ => ())
              matchCost.stop()
              val cost = matchCost.getTotalTimeSeconds
              if (cost < 1) logger.log(s"${AnsiColor.GREEN}成功捕获！步骤ID：$stepId，耗时：小于1s")
              else if (cost < 4) logger.log(s"${AnsiColor.GREEN}成功捕获！步骤ID：$stepId，耗时：${cost}s")
              else logger.warning(s"${AnsiColor.RED}成功捕获但耗时较长，请考虑对捕获条件进行优化。步骤ID：$stepId，耗时：${cost}s")
              FutureBridge(ssdlTask).as(Some(context))
            case None =>
              matchCost.stop()
              ZIO.succeed(None)
          }
        } else ZIO.succeed(None)
      }
    }

  @tailrec private def findMatchedStep(message: String, matchers: List[ContentMatcher])(implicit context: CommandExecuteContext): Option[ContentMatcher] = {
    matchers match {
      case matcher :: next =>
        if (matcher.isMatched(message)) Some(matcher)
        else findMatchedStep(message, next)
      case Nil => None
    }
  }

  private def buildMatcherScanList(eventMessage: ChatMessage): List[ContentMatcher] = {
    val ChatInfo(chatType, chatId) = ChatInfo(eventMessage)
    val chatScopeMatchers = MsgMatchers.custom.get().get(chatType).flatMap(_.get(chatId)).getOrElse(List.empty)
    val chatTypeScopeMatchers = eventMessage match {
      case _: GroupMessage | _: DiscussMessage => MsgMatchers.globalGroup.get()
      case _: PrivateMessage => MsgMatchers.globalPrivate.get()
    }
    val globalScopeMatchers = MsgMatchers.global.get()
    if (JamConfig.config.matchOutOfOrder) {
      Random.shuffle(chatScopeMatchers) ++ Random.shuffle(chatTypeScopeMatchers) ++ Random.shuffle(globalScopeMatchers)
    } else {
      chatScopeMatchers ++ chatTypeScopeMatchers ++ globalScopeMatchers
    }
  }
}
