package o.lartifa.jam.bionic

import zio.{Task, ZIO}

/**
 * 仿生行为初始化器
 *
 * Author: sinar
 * 2020/1/23 14:54
 */
object BehaviorInitializer {

  /**
   * 初始化
   */
  def init(): Task[Unit] =
    ZIO.logInfo("正在调整生物钟") *>
      ZIO.attempt(BiochronometerParser.parse()) *>
      ZIO.logInfo("生物钟调整完毕")
}
