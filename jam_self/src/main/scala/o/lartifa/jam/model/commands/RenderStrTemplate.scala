package o.lartifa.jam.model.commands

import o.lartifa.jam.common.exception.VarNotFoundException
import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.{CommandExecuteContext, VarKey}
import zio.{Task, ZIO}

/**
 * Author: sinar
 * 2020/7/18 16:20
 */
case class RenderStrTemplate(template: String, varKeys: Seq[VarKey] = Seq()) extends Command[String] {
  override def execute()(implicit context: CommandExecuteContext): Task[String] =
    if (isPlainString) ZIO.succeed(template)
    else {
      ZIO.foreach(varKeys)(k => FutureBridge(k.query).map(k -> _)).map { pairs =>
        val vars: Seq[String] = pairs.map { case (name, opt) => opt.getOrElse(throw VarNotFoundException(name)) }
        template.format(vars*)
      }
    }

  /** 该模板是否只是一个普通的字符串 */
  val isPlainString: Boolean = varKeys.isEmpty
}

object RenderStrTemplate {
  val Empty: RenderStrTemplate = RenderStrTemplate("")
}