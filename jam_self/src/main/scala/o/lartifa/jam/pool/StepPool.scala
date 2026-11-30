package o.lartifa.jam.pool

import cc.moecraft.logger.HyLogger
import cc.moecraft.logger.format.AnsiColor
import cn.hutool.core.date.StopWatch
import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.cool.qq.listener.base.Break
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext, Step}
import o.lartifa.jam.pool.StepPool.logger
import zio.{Task, ZIO}

import scala.collection.mutable
import scala.concurrent.Future
import zio.{Runtime, Unsafe}

/**
 * 步骤池（#43：goto 与 Executable 指令树均为 Task）
 *
 * Author: sinar
 * 2020/1/4 01:18
 */
class StepPool(private val steps: Map[Long, Step], private val names: Map[String, Map[ChatInfo, Long]]) {

  /**
   * 执行指定步骤
   *
   * @param stepId 步骤 id
   * @return 执行结果
   */
  @throws[ExecutionException]
  def goto(stepId: Long)(implicit context: CommandExecuteContext): Task[Unit] = {
    val cost = new StopWatch()
    cost.start()
    this.getById(stepId) match {
      case None =>
        cost.stop()
        ZIO.fail(ExecutionException(s"尝试执行步骤${stepId}时失败，原因：步骤缺失！"))
      case Some(step) =>
        step
          .execute()
          .tapBoth(
            err =>
              ZIO.attempt {
                cost.stop()
                val time = if (cost.getTotalTimeSeconds < 1) "小于1" else cost.getTotalTimeSeconds.toString
                err match {
                  case _: Break =>
                    logger.log(s"${AnsiColor.RED}步骤${stepId}打断了当前执行，当前耗时：${time}s")
                  case _ =>
                    logger.error(err)
                    logger.log(s"${AnsiColor.RED}步骤${stepId}执行失败，当前耗时：${time}s")
                }
              },
            _ =>
              ZIO.attempt {
                cost.stop()
                val time = if (cost.getTotalTimeSeconds < 1) "小于1" else cost.getTotalTimeSeconds.toString
                logger.log(s"${AnsiColor.GREEN}步骤${stepId}执行结束，总计耗时：${time}s")
              },
          )
    }
  }

  /** @deprecated 仅测试/遗留 Future 边缘；请用 [[goto]] */
  @throws[ExecutionException]
  @deprecated("Executable 已 Task 化，请用 goto", "m4")
  def gotoFuture(stepId: Long)(implicit context: CommandExecuteContext): Future[Unit] =
    StepPool.taskToFuture(goto(stepId))

  /**
   * 通过 ID 获取指定步骤
   *
   * @param stepId 步骤 id
   * @return 该步骤（Optional）
   */
  def getById(stepId: Long): Option[Step] = steps.get(stepId)

  /**
   * 通过步骤名获取指定步骤
   *
   * @param stepName 步骤名
   * @return 该步骤（Optional）
   */
  def getByName(stepName: String)(implicit context: CommandExecuteContext = null): Option[Step] = {
    names.get(stepName).map(idPairs => {
      val ids = idPairs.values
      if (ids.sizeIs > 1) {
        if (context != null) {
          idPairs.getOrElse(context.chatInfo, return None)
        } else throw ExecutionException(s"存在相同名称的步骤，且聊天情景缺失，请检查有关步骤：${stepName}的调用位置")
      } else if (ids.sizeIs == 1) {
        ids.head
      } else return None
    }).flatMap(getById)
  }

  /**
   * 步骤数量
   *
   * @return 数量
   */
  def size: Int = this.steps.size
}

object StepPool {
  private lazy val logger: HyLogger = JamContext.loggerFactory.get().getLogger(StepPool.getClass)

  def apply(steps: Map[Long, (Option[String], ChatInfo, Step)]): StepPool = {
    new StepPool(
      // 步骤映射
      steps.map {
        case (id, (_, _, step)) => id -> step
      }, {
        // 步骤名映射
        val names = mutable.Map[String, mutable.Map[ChatInfo, Long]]()
        steps.foreach {
          case (id, (nameOpt, chatInfo, _)) => nameOpt.foreach { name =>
            names.getOrElseUpdate(name, mutable.Map.empty).update(chatInfo, id)
          }
        }
        // Freeze mutable
        names.map {
          case (k, v) => k -> v.map {
            case (k2, v2) => k2 -> v2
          }.toMap
        }.toMap
      }
    )
  }

  /** Task → Future，给仍走 Future 的调用方 */
  private[jam] def taskToFuture[A](task: Task[A]): Future[A] =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.runToFuture(task)
    }
}