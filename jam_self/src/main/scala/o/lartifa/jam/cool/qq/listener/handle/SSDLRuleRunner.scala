package o.lartifa.jam.cool.qq.listener.handle

import o.lartifa.jam.onebot.ZioRuntime
import cc.moecraft.logger.HyLogger
import cn.hutool.core.date.StopWatch
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.cool.qq.listener.MsgMatchers
import o.lartifa.jam.cool.qq.listener.base.Break
import o.lartifa.jam.cool.qq.listener.fsm.FSMModeRouter
import o.lartifa.jam.cool.qq.listener.listenerCommonPool
import o.lartifa.jam.llm.{ChatFallbackService, LlmChatConfig, LlmChatSessionGate, SsdlRewriteClassify}
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage}
import o.lartifa.jam.pool.{JamContext, StepPool}
import zio.{Task, ZIO}

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.util.{Random, Try}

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
              val pool = JamContext.stepPool.get()
              val softRewrite = shouldSoftRewrite(eventMessage, stepId, pool)
              if (softRewrite) context.muteTextReply = true
              val runStep: Task[Unit] =
                pool.goto(stepId)(context).catchAll {
                  case break: Break =>
                    ZIO.succeed(logger.log(s"SSDL 执行被打断，退出码为：${break.exitCode}"))
                  case exception =>
                    ZIO.succeed {
                      logger.error(exception)
                      MasterUtil.notifyMaster(s"%s，步骤${stepId}执行失败了，原因是：${exception.getMessage}")
                    }
                } *> JamContext.messagePool.recordAPlaceholder(eventMessage, "已捕获并执行一次SSDL").unit
              val afterRewrite: Task[Unit] =
                if (!softRewrite) ZIO.unit
                else {
                  val refs = context.mutedTexts.toList
                  if (refs.nonEmpty) {
                    ChatFallbackService.shared.maybeRewriteFromSxdl(eventMessage, refs)
                  } else if (ChatFallbackService.isImmediateTrigger(eventMessage)) {
                    // 软命中但没收集到「回复」文案（如概率未中）：点名/@/私聊仍走 LLM 兜底，避免静默
                    ZIO.succeed(
                      logger.debug(s"软命中步骤$stepId 无参考且为点名触发，回落 LLM 兜底"),
                    ) *> ChatFallbackService.shared.maybeReply(eventMessage)
                  } else {
                    ZIO.succeed(logger.debug(s"软命中步骤$stepId 无参考文案，静默"))
                  }
                }
              matchCost.stop()
              val cost = matchCost.getTotalTimeSeconds
              val captureLog =
                if (cost < 1) ZIO.logInfo(s"成功捕获！步骤ID：$stepId，耗时：小于1s")
                else if (cost < 4) ZIO.logInfo(s"成功捕获！步骤ID：$stepId，耗时：${cost}s")
                else ZIO.logWarning(s"成功捕获但耗时较长，请考虑对捕获条件进行优化。步骤ID：$stepId，耗时：${cost}s")
              captureLog *> runStep *> afterRewrite.as(Some(context))
            case None =>
              matchCost.stop()
              ZIO.succeed(None)
          }
        } else ZIO.succeed(None)
      }
    }

  /** 总开关开 + 本会话开闲聊 + 步骤为软命中 → 静音改写 */
  private def shouldSoftRewrite(event: ChatMessage, stepId: Long, pool: StepPool): Boolean = {
    val llmOn =
      Try(LlmChatConfig.config).toOption.exists(c => c.enabled && c.apiKey.nonEmpty) &&
        LlmChatSessionGate.isAllowed(ChatInfo(event))
    if (!llmOn) false
    else
      pool.getById(stepId).exists(SsdlRewriteClassify.isSoftRewrite(_, pool))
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
      case _: GroupMessage => MsgMatchers.globalGroup.get()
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
