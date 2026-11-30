package o.lartifa.jam.model

import zio.Task

/**
 * 步骤对象
 *
 * Author: sinar
 * 2020/1/4 01:29 
 */
case class Step(id: Long, executable: Executable[_]) extends Executable[Unit] {
  /**
   * 执行
   *
   * @param context 执行上下文
   * @return 执行结果
   */
  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    executable.execute().unit
}