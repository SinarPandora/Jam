package o.lartifa.jam.plugins.lambda

import o.lartifa.jam.common.util.FutureBridge
import o.lartifa.jam.model.commands.{Command, RenderStrTemplate}
import o.lartifa.jam.model.{ChatInfo, CommandExecuteContext}
import o.lartifa.jam.plugins.lambda.runner.ScriptRunner
import zio.{Task, ZIO}

import java.util
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/**
 * 运行 Lambda 指令
 *
 * Author: sinar
 * 2021/11/11 23:54
 */
case class RunLambda(scriptPath: String, vars: Seq[RenderStrTemplate]) extends Command[Object] {
  private val scopedVars: mutable.Map[ChatInfo, util.HashMap[String, Object]] =
    mutable.HashMap().withDefaultValue(new util.HashMap[String, Object]())

  override def execute()(implicit context: CommandExecuteContext): Task[Object] =
    ZIO.foreach(vars)(_.execute()).flatMap { args =>
      FutureBridge(
        ScriptRunner.eval(
          scriptPath,
          context,
          Map(
            "$args" -> args.asJava,
            "$scope" -> scopedVars(context.chatInfo),
            "$rootScope" -> RunLambda.rootScopedVars,
          ),
        ),
      )
    }
}

object RunLambda {
  /** 跨所有 Lambda 指令共享的全局作用域（与文档「$rootScope 全局」一致） */
  private[lambda] val rootScopedVars: util.HashMap[String, Object] = new util.HashMap[String, Object]()
}