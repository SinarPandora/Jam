package o.lartifa.jam.plugins.push.command

import o.lartifa.jam.database.{BlocksSqlFutures, SourceSubListRow}
import o.lartifa.jam.model.commands.Command
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}

import scala.concurrent.{ExecutionContext, Future}
import zio.blocks.sql.*

/**
 * 列出订阅
 *
 * Author: sinar
 * 2022/6/8 22:37
 */
object ListSubscriptionsInChat extends Command[Int] {
  /**
   * 执行
   *
   * @param context 执行上下文
   * @param exec    异步上下文
   * @return 异步返回执行结果
   */
  override def execute()(implicit context: CommandExecuteContext, exec: ExecutionContext): Future[Int] = {
    val ChatInfo(chatType, chatId) = context.chatInfo
    BlocksSqlFutures.toFuture {
      BlocksSqlFutures.transactor.connect {
        sql"""
          SELECT obs.source_type, obs.source_identity, sub.is_paused
          FROM source_observer obs
          JOIN source_subscriber sub ON obs.id = sub.source_id
          WHERE sub.chat_type = $chatType AND sub.chat_id = $chatId
        """.query[SourceSubListRow]
      }.map { rows =>
        val sources = rows.map { row =>
          s"[${if (row.isPaused) "已暂停" else "订阅中"}] ${row.sourceType}：${row.sourceIdentity}"
        }
        if (sources.isEmpty) {
          reply(
            """当前没有任何订阅
              |------------------------
              |发送 .订阅 帮助 来查看操作提示""".stripMargin)
        } else {
          reply(
            s"""已订阅列表
               |------------------------
               |${sources.mkString("\n")}
               |------------------------
               |发送 .订阅 帮助 来查看操作提示""".stripMargin)
        }
        sources.size
      }
    }
  }
}
