package o.lartifa.jam.plugins.picbot

import o.lartifa.jam.database.schema.Tables
import o.lartifa.jam.database.{BlocksSqlFutures, WebPictureRecord}
import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.common.util.FutureBridge
import zio.Task
import zio.blocks.sql.*

/**
 * Author: sinar
 * 2020/7/26 12:57
 */
object PictureUtil {

  /**
   * 从数据库获取图片
   *
   * @param id      图片位置 ID
   * @param amount  图片数量
   * @param context 指令执行上下文
   * @return 图片列表
   */
  def getPictureById(id: Int, amount: Int = 1)(implicit context: CommandExecuteContext): Task[List[Tables.WebPicturesRow]] =
    for {
      enableR18 <- CONFIG_ALLOWED_R18.queryOrElseUpdate("false").map(_.toBoolean)
      isOnly <- CONFIG_MODE.queryOrElseUpdate(RANGE.str).map(_ == ONLY.str)
      list <- FutureBridge {
        val offsetLit = SqlLiteral(id.toString)
        val limitLit = SqlLiteral(amount.toString)
        BlocksSqlFutures.toFuture {
          BlocksSqlFutures.transactor.connect {
            if (enableR18 && isOnly) {
              sql"""
                SELECT * FROM web_pictures
                WHERE is_r18 = true
                ORDER BY pid
                LIMIT $limitLit OFFSET $offsetLit
              """.query[WebPictureRecord]
            } else if (enableR18 && !isOnly) {
              sql"""
                SELECT * FROM web_pictures
                ORDER BY pid
                LIMIT $limitLit OFFSET $offsetLit
              """.query[WebPictureRecord]
            } else {
              sql"""
                SELECT * FROM web_pictures
                WHERE is_r18 = false
                ORDER BY pid
                LIMIT $limitLit OFFSET $offsetLit
              """.query[WebPictureRecord]
            }
          }.map(_.map(WebPictureRecord.toWebPicturesRow).toList)
        }
      }
    } yield list
}