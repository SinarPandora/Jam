package o.lartifa.jam.model.commands

import java.security.SecureRandom

import o.lartifa.jam.model.CommandExecuteContext
import zio.{Task, ZIO}

/**
 * 随机数指令
 * [down, up)
 *
 * Author: sinar
 * 2020/1/4 00:07 
 */
case class RandomNumber(down: Int, up: Int) extends Command[Int] {
  override def execute()(implicit context: CommandExecuteContext): Task[Int] =
    ZIO.attempt(new SecureRandom().nextInt(up - down) + down)
}