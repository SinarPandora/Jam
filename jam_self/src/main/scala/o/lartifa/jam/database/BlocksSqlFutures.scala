package o.lartifa.jam.database

import zio.blocks.sql.zio.TransactorZIO
import zio.{Runtime, Task, Unsafe}

import scala.concurrent.Future

/**
 * Blocks SQL Task → Future 桥（#43 C1：插件/推送/图库对外仍 Future）
 */
object BlocksSqlFutures {
  def transactor: TransactorZIO = BlocksSql.sharedTransactor

  def toFuture[A](task: Task[A]): Future[A] =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.runToFuture(task)
    }
}
