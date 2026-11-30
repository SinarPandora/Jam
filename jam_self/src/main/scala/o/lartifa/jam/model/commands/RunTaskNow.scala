package o.lartifa.jam.model.commands

import o.lartifa.jam.model.CommandExecuteContext
import o.lartifa.jam.model.tasks.JamCronTask
import o.lartifa.jam.pool.CronTaskPool.TaskDefinition
import zio.{Task, ZIO}

/**
 * 立即执行任务指令
 *
 * Author: sinar
 * 2020/7/25 20:05
 */
case class RunTaskNow(task: Either[JamCronTask, TaskDefinition]) extends Command[Unit] {
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.attempt {
      task match {
        case Left(task) =>
          if (task.isRunning.get()) {
            reply(s"${task.name}已在运行中...")
          } else {
            reply(s"${task.name}已启动！")
            task.fireNow()
          }
        case Right(definition) =>
          reply(s"${definition.name}已启动！")
          definition.init().fireNow()
      }
    }.unit
}