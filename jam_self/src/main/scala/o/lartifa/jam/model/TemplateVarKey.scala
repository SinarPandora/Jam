package o.lartifa.jam.model

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.TemplateVarKey.TemplateVarSubType
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.pool.{JamContext, StepPool}

import scala.concurrent.Future
import scala.util.Try

/**
 * 模板变量
 *
 * Author: sinar
 * 2020/12/26 23:22
 */
class TemplateVarKey(valueVarKey: VarKey, subType: TemplateVarSubType) extends VarKey("模板变量", valueVarKey.category) {
  override def query(implicit context: CommandExecuteContext): Future[Option[String]] = {
    implicit val exec: scala.concurrent.ExecutionContext = context.executionContext
    valueVarKey.query.map(_.getOrElse(valueVarKey.name)).flatMap { value =>
      val inner: Future[Any] = subType match {
        case TemplateVarKey.At =>
          val qId = Try(value.toLong).getOrElse(throw ExecutionException(s"At参数不是合法的QQ号$value"))
          Future.successful(Cq.At(qId))
        case TemplateVarKey.QQFace =>
          val fId = Try(value.toInt).getOrElse(throw ExecutionException(s"QQ小表情Id不合法$value"))
          Future.successful(Cq.Face(fId))
        case TemplateVarKey.Image =>
          Future.successful(Cq.Image(value))
        case TemplateVarKey.Command =>
          val stepId = Try(value.toLong).getOrElse(throw ExecutionException(s"指令编号不合法$value"))
          StepPool.taskToFuture(
            JamContext.stepPool.get().getById(stepId)
              .getOrElse(throw ExecutionException(s"编号为${stepId}的指令不存在"))
              .execute(),
          )
      }
      inner.map(it => Some(it.toString))
    }
  }
}

object TemplateVarKey {

  sealed abstract class TemplateVarSubType(val prefixes: Set[String])

  case object At extends TemplateVarSubType(Set("@"))

  case object QQFace extends TemplateVarSubType(Set("#"))

  case object Image extends TemplateVarSubType(Set("图", "P"))

  case object Command extends TemplateVarSubType(Set("&"))

}