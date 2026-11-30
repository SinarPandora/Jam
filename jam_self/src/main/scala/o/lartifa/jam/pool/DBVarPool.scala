package o.lartifa.jam.pool

import o.lartifa.jam.onebot.ZioRuntime
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.common.util.TimeUtil
import o.lartifa.jam.database.schema.Tables
import o.lartifa.jam.database.{BlocksSql, VariableRecord}
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.onebot.domain.ChatMessage
import zio.blocks.sql.zio.TransactorZIO

import java.time.LocalDateTime
import scala.concurrent.{ExecutionContext, Future}
// sql.* 必须放最后：否则会把根包名 zio 盖成 zio.blocks.sql.zio
import zio.blocks.sql.*
import _root_.zio.{Runtime, Task, Unsafe}

/**
 * 变量池（#43：Blocks SQL 窄竖切——存储硬切，对外仍 Future）。
 *
 * Docs: https://zioblocks.com/guides/sql-from-zio.md
 *
 * Author: sinar
 * 2020/1/3 23:58
 */
class DBVarPool(
  transactor: TransactorZIO = BlocksSql.sharedTransactor,
)(implicit exec: ExecutionContext) extends VariablePool {

  /**
   * 更新变量，不存在时报错
   *
   * @param name    变量名
   * @param value   变量值
   * @param context 执行上下文
   * @return 更新结果
   */
  override def update(name: String, value: String)(implicit context: CommandExecuteContext = null): Future[String] = {
    val ChatInfo(chatType, chatId) = if (context == null) ChatInfo.None else context.chatInfo
    val now = nowLocal
    toFuture {
      transactor.connect {
        sql"""
          UPDATE variables
          SET value = $value, last_update_date = $now
          WHERE chat_id = $chatId AND chat_type = $chatType AND name = $name
        """.update
      }.map { count =>
        if (count != 1) throw ExecutionException(s"变量更新失败，其可能不存在！变量名为：$name")
        else value
      }
    }
  }

  /**
   * 更新变量，若变量不存在，则将其设置默认值
   *
   * @param name    变量名
   * @param value   变量值
   * @param context 执行上下文
   * @return 执行结果
   */
  override def updateOrElseSet(name: String, value: String)(implicit context: CommandExecuteContext = null): Future[String] =
    get(name).flatMap {
      case Some(_) => update(name, value)
      case None => add(name, value).map(_ => value)
    }

  /**
   * 更新变量，若变量不存在，则使用默认值（不更新）
   *
   * @param name    变量名
   * @param value   变量值
   * @param context 执行上下文
   * @return 执行结果
   */
  override def updateOrElseUse(name: String, value: String)(implicit context: CommandExecuteContext = null): Future[String] =
    DBVarPool.updateOrElseUse(get(name), update(name, value), value)(exec)

  /**
   * 添加变量
   *
   * @param name    变量名
   * @param value   变量值
   * @param context 执行上下文
   * @return 添加结果
   */
  private def add(name: String, value: String)(implicit context: CommandExecuteContext = null): Future[Boolean] = {
    val ChatInfo(chatType, chatId) = if (context == null) ChatInfo.None else context.chatInfo
    val now = nowLocal
    val textType = "TEXT"
    toFuture {
      transactor.connect {
        // 列名与 Flyway V2 一致（PG 下 type/value 可作标识符；H2 测库用 NON_KEYWORDS）
        sql"""
          INSERT INTO variables (name, chat_type, chat_id, value, type, last_update_date)
          VALUES ($name, $chatType, $chatId, $value, $textType, $now)
        """.update
      }.map { count =>
        if (count != 1) throw ExecutionException(s"变量更新失败！变量名为：$name")
        else true
      }
    }
  }

  /**
   * 获取变量
   *
   * @param name    变量名
   * @param context 执行上下文
   * @return 变量值（Optional）
   */
  override def get(name: String)(implicit context: CommandExecuteContext = null): Future[Option[String]] = {
    val ChatInfo(chatType, chatId) = if (context == null) ChatInfo.None else context.chatInfo
    toFuture {
      transactor.connect {
        sql"""
          SELECT value FROM variables
          WHERE chat_id = $chatId AND chat_type = $chatType AND name = $name
        """.query[String]
      }.map(_.headOption)
    }
  }

  /**
   * 取或更新变量
   *
   * @param name    变量名
   * @param orElse  若不存在，则用该值更新并返回
   * @param context 执行上下文
   * @return 变量值
   */
  override def getOrElseUpdate(name: String, orElse: String)(implicit context: CommandExecuteContext = null): Future[String] =
    get(name).flatMap {
      case Some(value) => Future.successful(value)
      case None => add(name, orElse).map(_ => orElse)
    }

  /**
   * 删除变量
   *
   * @param name    变量名
   * @param context 执行上下文
   * @return true：删除成功
   */
  override def delete(name: String)(implicit context: CommandExecuteContext = null): Future[Boolean] = {
    val ChatInfo(chatType, chatId) = if (context == null) ChatInfo.None else context.chatInfo
    toFuture {
      transactor.connect {
        sql"""
          DELETE FROM variables
          WHERE chat_id = $chatId AND chat_type = $chatType AND name = $name
        """.update
      }.as(true)
    }
  }

  /**
   * 清除当前会话中的全部变量
   *
   * @param eventMessage 消息事件
   * @return true：删除成功
   */
  override def cleanAllInChat(eventMessage: ChatMessage): Future[Boolean] = {
    val ChatInfo(chatType, chatId) = ChatInfo(eventMessage)
    toFuture {
      transactor.connect {
        sql"""
          DELETE FROM variables
          WHERE chat_id = $chatId AND chat_type = $chatType
        """.update
      }.as(true)
    }
  }

  /**
   * 清除全部变量
   *
   * @return true：删除成功
   */
  override def cleanAll(): Future[Boolean] =
    toFuture {
      transactor.connect {
        sql"""DELETE FROM variables""".update
      }.as(true)
    }

  /**
   * 列出全部变量
   *
   * @return 全部变量
   */
  override def listAll(): Future[Seq[Tables.VariablesRow]] =
    toFuture {
      transactor.connect {
        sql"""SELECT * FROM variables""".query[VariableRecord]
      }.map(_.map(VariableRecord.toVariablesRow).toSeq)
    }

  /**
   * 列出当前会话中的变量
   *
   * @param eventMessage 消息事件
   * @return 全部变量
   */
  override def listAllInChart(eventMessage: ChatMessage): Future[Seq[Tables.VariablesRow]] = {
    val ChatInfo(chatType, chatId) = ChatInfo(eventMessage)
    toFuture {
      transactor.connect {
        sql"""
          SELECT * FROM variables
          WHERE chat_type = $chatType AND chat_id = $chatId
        """.query[VariableRecord]
      }.map(_.map(VariableRecord.toVariablesRow).toSeq)
    }
  }

  private def nowLocal: LocalDateTime =
    TimeUtil.currentTimeStamp.toLocalDateTime

  private def toFuture[A](task: Task[A]): Future[A] =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.runToFuture(task)
    }
}

object DBVarPool {
  private implicit val executionContext: ExecutionContext = ZioRuntime.executionContext

  def apply(): DBVarPool = new DBVarPool()

  /**
   * 变量存在时更新，不存在时直接使用默认值（纯 Future 逻辑，不依赖数据库）
   *
   * @param lookup   查询变量是否存在
   * @param doUpdate 变量存在时执行的更新
   * @param default  变量不存在时的默认值
   */
  private[jam] def updateOrElseUse(lookup: => Future[Option[String]], doUpdate: => Future[String], default: String)
                                  (exec: ExecutionContext): Future[String] =
    lookup.flatMap {
      case Some(_) => doUpdate
      case None => Future.successful(default)
    }(exec)
}
