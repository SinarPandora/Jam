package o.lartifa.jam.plugins.push.scanner

import o.lartifa.jam.onebot.ZioRuntime
import cc.moecraft.logger.HyLogger
import o.lartifa.jam.common.config.PluginConfig
import o.lartifa.jam.common.exception.ParseFailException
import o.lartifa.jam.common.util.{FutureBridge, TimeUtil}
import o.lartifa.jam.database.BlocksSqlFutures
import o.lartifa.jam.model.ChatInfo
import o.lartifa.jam.model.tasks.JamCronTask
import o.lartifa.jam.plugins.push.scanner.SourceScanTask.{Subscriber, logger}
import o.lartifa.jam.plugins.push.source.SourceIdentity
import o.lartifa.jam.plugins.push.template.{RenderResult, SourceContent}
import o.lartifa.jam.pool.{CronTaskPool, JamContext}
import zio.Task
import zio.blocks.schema.Schema
import zio.blocks.sql.*

import scala.concurrent.{ExecutionContext, Future}
import scala.io.AnsiColor
import scala.util.{Failure, Success, Try}

/**
 * 源扫描任务
 *
 * Author: sinar
 * 2022/6/12 22:14
 */
class SourceScanTask(name: String) extends JamCronTask(name) {

  private final case class ActiveSubRow(
    sourceType: String,
    sourceIdentity: String,
    id: Long,
    chatType: String,
    chatId: Long,
    lastKey: String,
  )
  private implicit val activeSubSchema: Schema[ActiveSubRow] = Schema.derived

  /**
   * 执行定时任务内容
   *
   * @return 并发占位符
   */
  override def run(): Task[Unit] = {
    implicit val exec: ExecutionContext = CronTaskPool.cronTaskWaitingPool
    FutureBridge {
      BlocksSqlFutures.toFuture {
        BlocksSqlFutures.transactor.connect {
          sql"""
            SELECT obs.source_type, obs.source_identity, sub.id, sub.chat_type, sub.chat_id, sub.last_key
            FROM source_observer obs
            JOIN source_subscriber sub ON obs.id = sub.source_id
            WHERE NOT obs.is_paused AND NOT sub.is_paused
          """.query[ActiveSubRow]
        }
      }.map { rows =>
        val sourceInfo: Map[SourceIdentity, Seq[Subscriber]] = rows
          .map { row =>
            val identity = SourceIdentity(row.sourceType, row.sourceIdentity)
            identity -> Subscriber(row.id, ChatInfo(row.chatType, row.chatId), row.lastKey, identity)
          }
          .groupMap(_._1)(_._2)
        sourceInfo.foreach {
          case (identity@SourceIdentity(sourceType, _), subscribers) =>
            SourceScanner.scanners.get(sourceType).foreach { scanner =>
              scanner
                .scan(identity)(ZioRuntime.executionContext)
                .filter(_.nonEmpty)
                .map(_.get)
                .onComplete {
                  case Failure(exception) => logger.error(exception)
                  case Success(content) =>
                    subscribers.foreach { subscriber =>
                      createPushTask(content, subscriber)
                    }
                }
            }
        }
      }
    }
  }


  /**
   * 创建推送任务
   *
   * @param content    源内容
   * @param subscriber 订阅者数据
   * @param ec         异步上下文
   * @return 推送任务
   */
  def createPushTask(content: SourceContent, subscriber: Subscriber)(implicit ec: ExecutionContext = ZioRuntime.executionContext): Unit = {
    val SourceContent(messageKey, RenderResult(message)) = content
    val Subscriber(id, chatInfo, lastKey, identity) = subscriber
    val pushF: Future[Boolean] =
      if (messageKey != lastKey) {
        BlocksSqlFutures.toFuture {
          BlocksSqlFutures.transactor.connect {
            sql"""
              SELECT COUNT(*) FROM source_push_history
              WHERE subscriber_id = $id AND message_key = $messageKey
            """.query[Long]
          }.map(_.headOption.exists(_ > 0))
        }.flatMap { pushed =>
          if (!pushed) {
            val now = TimeUtil.currentTimeStamp.toLocalDateTime
            BlocksSqlFutures.toFuture {
              for {
                _ <- BlocksSqlFutures.transactor.connect {
                  sql"""
                    UPDATE source_subscriber
                    SET last_key = $messageKey, last_update_time = $now
                    WHERE id = $id
                  """.update
                }
                _ <- BlocksSqlFutures.transactor.connect {
                  sql"""
                    INSERT INTO source_push_history (subscriber_id, message_key)
                    VALUES ($id, $messageKey)
                  """.update
                }
              } yield {
                import ChatInfo.ChatInfoReply
                Try(chatInfo.sendMsg(message)).recover(logger.error(_))
                true
              }
            }
          } else Future.successful(false)
        }
      } else Future.successful(false)
    pushF.onComplete {
      case Failure(exception) =>
        logger.error(s"推送出现错误，消息标识：$messageKey，消息内容：$message，消息源：$identity，目标聊天：$chatInfo", exception)
      case Success(isPushed) =>
        if (isPushed) logger.debug(s"消息成功推送，消息标识：$messageKey，消息内容：$message，消息源：$identity，目标聊天：$chatInfo")
    }
  }
}

object SourceScanTask {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(classOf[SourceScanTask])

  /**
   * 初始化源扫描任务
   */
  def init(): Unit = {
    logger.log(s"${AnsiColor.GREEN}[源订阅] ${AnsiColor.YELLOW}正在初始化")
    JamContext.cronTaskPool.get().getActiveTasks(SourceScanTask.name).left
      .getOrElse(throw ParseFailException("源扫描任务尚未初始化"))
      .setUp(s"*/${PluginConfig.config.sourcePush.scanFrequency} * * * *")
    logger.log(s"${AnsiColor.GREEN}[源订阅] 初始化成功，已设定为每 ${PluginConfig.config.sourcePush.scanFrequency} 分钟扫描一次")
  }

  val name: String = "源扫描"
  case class Subscriber(id: Long, chatInfo: ChatInfo, lastKey: String, identity: SourceIdentity)
}
