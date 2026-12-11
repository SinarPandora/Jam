package o.lartifa.jam.model.tasks

import o.lartifa.jam.llm.LLMDreamService
import zio.{Task, ZIO}

/**
 * 中午轻量记忆整理：只整理，不发催睡/午休提醒，不切睡眠模式。
 */
class NoonMemoryConsolidate(name: String) extends JamCronTask(name) {
  override def run(): Task[Unit] =
    ZIO.logInfo("开始中午轻量记忆整理") *>
      LLMDreamService.shared.runNoon().catchAllCause { cause =>
        val msg =
          cause.failureOption
            .orElse(cause.dieOption.collect { case t: Throwable => t })
            .map(_.getMessage)
            .getOrElse(cause.prettyPrint.take(200))
        ZIO.logWarning(s"中午记忆整理失败：$msg")
      } *>
      ZIO.logInfo("中午轻量记忆整理结束")
}
