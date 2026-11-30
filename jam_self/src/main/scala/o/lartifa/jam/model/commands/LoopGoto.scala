package o.lartifa.jam.model.commands
import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 循环执行指令
 *
 * Author: sinar
 * 2020/7/23 20:37
 */
case class LoopGoto(stepIds: List[Long], inOrder: Boolean, times: Int) extends Command[Unit] {
  protected val run: OneByOne = OneByOne(stepIds, inOrder)

  override def execute()(implicit context: CommandExecuteContext): Task[Unit] =
    ZIO.foreachDiscard(1 to times)(_ => run.execute()).unit
}

object LoopGoto {
  sealed abstract class Mode(val str: String, val value: Boolean)
  case object InOrder extends Mode("循环顺序", true)
  case object NotInOrder extends Mode("循环", false)
}