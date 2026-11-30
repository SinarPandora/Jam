package o.lartifa.jam.model

import zio.Task

/**
 * 可执行对象
 *
 * Author: sinar
 * 2020/1/4 18:59
 */
trait Executable[T] {
  /**
   * 执行
   *
   * @param context 执行上下文
   * @return 执行结果
   */
  def execute()(implicit context: CommandExecuteContext): Task[T]
}
