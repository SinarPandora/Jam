package o.lartifa.jam.plugins.picbot

import cc.moecraft.logger.HyLogger
import cn.hutool.core.text.CharSequenceUtil
import o.lartifa.jam.common.config.JSONConfig.formats
import o.lartifa.jam.common.config.PluginConfig
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.database.BlocksSql
import o.lartifa.jam.model.tasks.JamCronTask
import o.lartifa.jam.plugins.picbot.APIResponse.*
import o.lartifa.jam.plugins.picbot.FetchPictureTask.logger
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.pool.{CronTaskPool, JamContext}
import org.json4s.jackson.Serialization.read
import zio.{Runtime, Task, Unsafe}
import zio.blocks.sql.*

import java.util.Base64
import java.util.concurrent.ForkJoinPool
import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future}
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

  protected var currentPool: Option[ForkJoinPool] = None

  /**
   * 执行定时任务内容
   *
   * @return 并发占位符
   */
  override def run(): Task[Unit] = {
    implicit val exec: ExecutionContext = CronTaskPool.cronTaskWaitingPool
    FutureBridge {
    MasterUtil.notifyMaster("图片更新任务开始")
    val (pool, content) = startWorkingPool()
    currentPool = Some(pool)
    Future.sequence((1 to 10)
      .map(_ => doDownload()(content)
        .recover { case e => logger.error("API调用出现未知错误", e); 0 }))
      .map { counts =>
        counts.foreach(count => logger.log(s"已添加：${count}张图片"))
        val result = counts.sum
        logger.log(s"已添加：${result}张图片")
        MasterUtil.notifyMaster(s"图片更新任务结束，已添加：${result}张图片")
      }
    }
  }


  /**
   * 完成后执行
   */
  override def postRun(): Unit = {
    currentPool.getOrElse(return).shutdown()
  }

  /**
   * 新建线程池 + 异步上下文
   * 因为定时任务线程池是无界的，放任下去可能导致内存溢出
   * 这里创建额外的最大五线程的线程池进行约束
   *
   * @return 线程池，上下文元祖
   */
  private def startWorkingPool(): (ForkJoinPool, ExecutionContext) = {
    val pool = new ForkJoinPool(3)
    (pool, ExecutionContext.fromExecutor(pool))
  }

  /**
   * 执行一次请求 + 下载任务
   *
   * @param exec 异步执行上下文
   * @return 影响行数
   */
  private def doDownload()(implicit exec: ExecutionContext): Future[Int] = {
    val rawResponse = requests.get(API, check = false)
    if (rawResponse.statusCode == 429) {
      logger.warning("API请求次数已达上限")
      Future.successful(0)
    } else if (rawResponse.statusCode == 200) {
      val resp = read[Response](rawResponse.text())
      if (CharSequenceUtil.isNotBlank(resp.error)) {
        logger.warning("本次API调用失败，错误：{}", resp.error)
        Future.successful(0)
      } else {
        val dataList = read[Response](rawResponse.text()).data.filter(_.urls.contains("original"))
        Future.sequence(dataList.map(upsertPicture)).map(_.sum)
      }
    } else {
      logger.warning("本次API调用失败，错误码：{}，响应：{}", rawResponse.statusCode, rawResponse.text())
      Future.successful(0)
    }
  }

  /**
   * 下载图片并 upsert 到 web_pictures
   *
   * @param data JSON 数据
   * @param exec 异步执行上下文
   * @return 影响行数（0/1）
   */
  private def upsertPicture(data: PicData)(implicit exec: ExecutionContext): Future[Int] = Future {
    downloadPicture(data.urls("original"))
  }.flatMap {
    case None => Future.successful(0)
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
      Unsafe.unsafe { implicit u =>
        Runtime.default.unsafe.runToFuture {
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
    } else Try(requests.get(url).bytes pipe encoder.encodeToString) match {
      case Failure(_) => logger.debug(s"图片下载失败，正在重试：$url"); downloadPicture(url, retry + 1)
      case Success(value) => logger.debug(s"图片下载完成：$url"); Some(value)
    }
  }
}

object FetchPictureTask {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(FetchPictureTask.getClass)
}
