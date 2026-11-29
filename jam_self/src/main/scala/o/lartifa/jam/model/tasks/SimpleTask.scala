package o.lartifa.jam.model.tasks

import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.config.BotConfig
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.cool.qq.listener.BanList
import o.lartifa.jam.model.tasks.SimpleTask.{logger, unsafeMockContext}
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext, Executable}
import o.lartifa.jam.onebot.domain.{ChatMessage, GroupMessage, PrivateMessage, SenderInfo}
import o.lartifa.jam.pool.{JamContext, CronTaskPool}
import zio.{Duration, Task, ZIO}

import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.TimeUnit
import scala.concurrent.ExecutionContext

/**
 * 简单任务
 *
 * Author: sinar
 * 2021/1/3 13:18
 */
class SimpleTask(id: Long, name: String, val cronExp: String, chatInfo: ChatInfo, executable: Executable[?])
  extends JamCronTask(id = id.toString, name = name, chatInfo = chatInfo, onlyOnce = false) {
  /**
   * 执行定时任务内容
   * 模拟执行上下文并执行任务
   *
   * @return 并发占位符
   */
  override def run(): Task[Unit] = {
    implicit val exec: ExecutionContext = CronTaskPool.cronTaskWaitingPool
    if (chatInfo.chatId == -1) {
      lazy val friends = JamContext.bot.get().friendIds
        .diff(BanList.user)
        .map(qId => chatInfo.copy(chatId = qId))
      lazy val groups = JamContext.bot.get().groupIds
        .diff(BanList.group)
        .map(qId => chatInfo.copy(chatId = qId))
      val qIDs: List[ChatInfo] = (chatInfo.chatType match {
        case MessageType.PRIVATE => friends
        case MessageType.GROUP => groups
        case MessageType.NONE => friends ++ groups
        case MessageType.DISCUSS => throw ExecutionException("STDL任务暂不支持讨论组")
      }).toList
      ZIO.foreach(qIDs) { it =>
        ZIO.sleep(Duration.fromScala(scala.concurrent.duration.Duration(2, TimeUnit.SECONDS))) *>
          FutureBridge(
            executable.execute()(unsafeMockContext(it), exec).recover { err =>
              logger.error(err)
              err
            }
          )
      }.unit
    } else {
      FutureBridge(executable.execute()(unsafeMockContext(chatInfo), exec).map(_ => ()))
    }
  }
}

object SimpleTask {
  private val logger: HyLogger = JamContext.loggerFactory.get().getLogger(SimpleTask.getClass)

  /**
   * 【不安全】创建 mocked 指令执行上下文
   *
   * @param chatInfo 会话信息
   * @param exec     异步执行上下文
   * @return mocked 指令执行上下文
   */
  private def unsafeMockContext(chatInfo: ChatInfo)(implicit exec: ExecutionContext): CommandExecuteContext = {
    val outbound = JamContext.outbound.get()
    if (outbound == null) throw ExecutionException("出站网关尚未就绪")
    val message = "STDL定时任务自动触发"
    val time = Instant.now.getEpochSecond
    val mockedEvent: ChatMessage = chatInfo.chatType match {
      case MessageType.PRIVATE =>
        PrivateMessage(
          postType = "TASK",
          messageType = MessageType.PRIVATE,
          messageId = -1L,
          senderId = chatInfo.chatId,
          selfId = BotConfig.qID,
          time = time,
          message = message,
          rawMessage = message,
          font = -1L,
          subType = None,
          sender = SenderInfo(chatInfo.chatId),
          outbound = outbound,
        )
      case MessageType.GROUP =>
        GroupMessage(
          postType = "TASK",
          messageType = MessageType.GROUP,
          messageId = -1L,
          senderId = chatInfo.chatId,
          selfId = BotConfig.qID,
          time = time,
          message = message,
          rawMessage = message,
          font = -1L,
          subType = None,
          groupId = chatInfo.chatId,
          sender = SenderInfo(chatInfo.chatId),
          outbound = outbound,
        )
      case MessageType.DISCUSS => throw ExecutionException("STDL任务暂不支持讨论组")
    }
    new CommandExecuteContext(
      mockedEvent,
      JamContext.variablePool,
      JamContext.messagePool,
      JamContext.stepPool.get(),
      exec,
      Timestamp.from(Instant.now)
    )
  }

  def apply(id: Long, name: Option[String], cronExp: String, chatInfo: ChatInfo, executable: Executable[?]): SimpleTask = {
    new SimpleTask(id, name.getOrElse(id.toString), cronExp, chatInfo, executable)
  }
}
