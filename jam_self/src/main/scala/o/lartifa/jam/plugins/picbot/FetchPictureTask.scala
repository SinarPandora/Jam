package o.lartifa.jam.plugins.picbot

import cc.moecraft.logger.HyLogger
import cn.hutool.core.text.CharSequenceUtil
import o.lartifa.jam.common.config.JSONConfig.formats
import o.lartifa.jam.common.config.PluginConfig
import o.lartifa.jam.common.util.{MasterUtil, TimedHttp}
import o.lartifa.jam.database.BlocksSql
import o.lartifa.jam.model.tasks.JamCronTask
import o.lartifa.jam.plugins.picbot.APIResponse.*
import o.lartifa.jam.plugins.picbot.FetchPictureTask.logger
import o.lartifa.jam.pool.JamContext
import org.json4s.jackson.Serialization.read
import zio.{Task, ZIO}
import zio.blocks.sql.*

import java.util.Base64
import scala.annotation.tailrec
import scala.util.chaining.*
import scala.util.{Failure, Success, Try}

/**
 * 获取并下载图片任务
 *
 * Author: sinar
 * 2020/7/26 00:36
 */
class FetchPictureTask(name: String) extends JamCronTask(name) {

  def API: String = s"https://api.lolicon.app/setu/v2?r18=2" +
    s"&num=${PluginConfig.config.picBot.apiBatchSize}" +
    s"&proxy=${PluginConfig.config.picBot.pixivProxy}"

  private val encoder: Base64.Encoder = Base64.getEncoder

  /**
   * 执行定时任务内容
   *
   * @return 并发占位符
   */
  override def run(): Task[Unit] =
    for {
      _ <- ZIO.succeed(MasterUtil.notifyMaster("图片更新任务开始"))
      counts <- ZIO.foreachPar((1 to 10).toList) { _ =>
        doDownload.catchAll { e =>
          ZIO.succeed {
            logger.error("API调用出现未知错误", e)
            0
          }
        }
      }.withParallelism(3)
      _ <- ZIO.succeed {
        counts.foreach(count => logger.log(s"已添加：${count}张图片"))
        val result = counts.sum
        logger.log(s"已添加：${result}张图片")
        MasterUtil.notifyMaster(s"图片更新任务结束，已添加：${result}张图片")
      }
    } yield ()

  /**
   * 执行一次请求 + 下载任务
   *
   * @return 影响行数
   */
  private def doDownload: Task[Int] =
    ZIO.attemptBlocking {
      val rawResponse = TimedHttp.get(API, check = false)
      (rawResponse.statusCode, rawResponse.text())
    }.flatMap {
      case (429, _) =>
        ZIO.succeed {
          logger.warning("API请求次数已达上限")
          0
        }
      case (200, body) =>
        val resp = read[Response](body)
        if (CharSequenceUtil.isNotBlank(resp.error)) {
          ZIO.succeed {
            logger.warning("本次API调用失败，错误：{}", resp.error)
            0
          }
        } else {
          val dataList = resp.data.filter(_.urls.contains("original"))
          ZIO.foreachPar(dataList)(upsertPicture).map(_.sum)
        }
      case (code, body) =>
        ZIO.succeed {
          logger.warning("本次API调用失败，错误码：{}，响应：{}", code, body)
          0
        }
    }

  /**
   * 下载图片并 upsert 到 web_pictures
   *
   * @param data JSON 数据
   * @return 影响行数（0/1）
   */
  private def upsertPicture(data: PicData): Task[Int] =
    ZIO.attemptBlocking(downloadPicture(data.urls("original"))).flatMap {
      case None => ZIO.succeed(0)
      case Some(base64Data) =>
        val pid = data.pid
        val uid = data.uid
        val title = data.title
        val author = data.author
        val url = data.urls("original")
        val isR18 = data.r18
        val width = data.width
        val height = data.height
        val tags = data.tags.mkString("，")
        BlocksSql.sharedTransactor.connect {
          sql"""
            INSERT INTO web_pictures (pid, uid, title, author, url, is_r18, width, height, tags, base64_data)
            VALUES ($pid, $uid, $title, $author, $url, $isR18, $width, $height, $tags, $base64Data)
            ON CONFLICT (pid) DO UPDATE SET
              uid = EXCLUDED.uid,
              title = EXCLUDED.title,
              author = EXCLUDED.author,
              url = EXCLUDED.url,
              is_r18 = EXCLUDED.is_r18,
              width = EXCLUDED.width,
              height = EXCLUDED.height,
              tags = EXCLUDED.tags,
              base64_data = EXCLUDED.base64_data
          """.update
        }
    }

  /**
   * 下载指定图片，每张图片最多尝试四次
   *
   * @param url   图片地址
   * @param retry 尝试次数
   * @return 图片数据
   */
  @tailrec
  private def downloadPicture(url: String, retry: Int = 0): Option[String] = {
    logger.debug(s"开始下载图片：$url")
    if (retry > 3) {
      logger.warning(s"图片下载失败且尝试次数过多，地址：$url")
      None
    } else Try(TimedHttp.get(url).bytes pipe encoder.encodeToString) match {
      case Failure(_) => logger.debug(s"图片下载失败，正在重试：$url"); downloadPicture(url, retry + 1)
      case Success(value) => logger.debug(s"图片下载完成：$url"); Some(value)
    }
  }
}

object FetchPictureTask {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(FetchPictureTask.getClass)
}
