package o.lartifa.jam.model.tasks

import o.lartifa.jam.common.config.{JamConfig, SystemConfig}
import o.lartifa.jam.common.util.MasterUtil
import o.lartifa.jam.llm.LLMReplyFrequency
import zio.{Task, ZIO}

import scala.util.Try

/**
 * 调整大模型主动闲聊回复频率
 *
 * Author: sinar
 * 2020/1/23 14:26
 */
class ChangeRespFrequency(
  val freq: Int,
  notifyMaster: String => Unit = msg => MasterUtil.notifyMaster(msg),
) extends JamCronTask(name = "回复频率变更") {
  private def botName: String = Try(JamConfig.config.name).getOrElse("果酱")

  override def run(): Task[Unit] = ZIO.attempt {
    LLMReplyFrequency.setOverride(freq)
    if (SystemConfig.debugMode) {
      notifyMaster(s"${botName}的闲聊回复频率已变更为：$freq%")
    }
  } *> ZIO.logInfo(s"${botName}的闲聊回复频率已变更为：$freq%")
}

object ChangeRespFrequency {
  /**
   * 构造器
   *
   * @param freq 回复频率
   * @return 调整回复频率 task 实例
   */
  def apply(freq: Int): ChangeRespFrequency = new ChangeRespFrequency(freq)
}
