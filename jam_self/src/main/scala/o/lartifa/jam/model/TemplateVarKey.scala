package o.lartifa.jam.model

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.model.TemplateVarKey.TemplateVarSubType
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.pool.JamContext
import zio.{Task, ZIO}

import scala.util.Try

/**
 * 模板变量
 *
 * Author: sinar
 * 2020/12/26 23:22
 */
class TemplateVarKey(valueVarKey: VarKey, subType: TemplateVarSubType) extends VarKey("模板变量", valueVarKey.category) {
  override def query(implicit context: CommandExecuteContext): Task[Option[String]] =
    for {
      raw <- valueVarKey.query.map(_.getOrElse(valueVarKey.name))
      inner <- subType match {
        case TemplateVarKey.At =>
          ZIO.attempt {
            val qId = Try(raw.toLong).getOrElse(throw ExecutionException(s"At参数不是合法的QQ号$raw"))
            Cq.At(qId)
          }
        case TemplateVarKey.QQFace =>
          ZIO.attempt {
            val fId = Try(raw.toInt).getOrElse(throw ExecutionException(s"QQ小表情Id不合法$raw"))
            Cq.Face(fId)
          }
        case TemplateVarKey.Image =>
          ZIO.succeed(Cq.Image(raw))
        case TemplateVarKey.Command =>
          val stepId = Try(raw.toLong).getOrElse(throw ExecutionException(s"指令编号不合法$raw"))
          JamContext.stepPool
            .get()
            .getById(stepId)
            .getOrElse(throw ExecutionException(s"编号为${stepId}的指令不存在"))
            .execute()
            .map(_.toString)
      }
    } yield Some(inner.toString)
}

object TemplateVarKey {

  sealed abstract class TemplateVarSubType(val prefixes: Set[String])

  case object At extends TemplateVarSubType(Set("@"))

  case object QQFace extends TemplateVarSubType(Set("#"))

  case object Image extends TemplateVarSubType(Set("图", "P"))

  case object Command extends TemplateVarSubType(Set("&"))

}