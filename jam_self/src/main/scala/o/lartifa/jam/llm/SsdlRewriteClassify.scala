package o.lartifa.jam.llm

import o.lartifa.jam.model.commands.*
import o.lartifa.jam.model.structure.*
import o.lartifa.jam.model.{Executable, Step}
import o.lartifa.jam.plugins.lambda.RunLambda
import o.lartifa.jam.pool.StepPool

import scala.collection.mutable

/**
 * 判断 SXDL 步骤能否走「静音发话 → LLM 改写」。
 * 软：仅文本「回复」+ 无外发副作用；硬：Ask/图/语音/视频/分享/Lambda 等。
 */
object SsdlRewriteClassify {

  /** 可达指令树里不含硬外发则为软命中 */
  def isSoftRewrite(step: Step, pool: StepPool): Boolean =
    !hasHardOutbound(step.executable, pool, mutable.Set.empty, depth = 0)

  private def hasHardOutbound(
    exe: Executable[_],
    pool: StepPool,
    visiting: mutable.Set[Long],
    depth: Int,
  ): Boolean = {
    if (depth > 48) return true
    exe match {
      case s: Step =>
        if (!visiting.add(s.id)) false
        else {
          val hard = hasHardOutbound(s.executable, pool, visiting, depth + 1)
          visiting.remove(s.id)
          hard
        }
      case And(commands) =>
        commands.exists(hasHardOutbound(_, pool, visiting, depth + 1))
      case RandomOr(commands) =>
        commands.exists(hasHardOutbound(_, pool, visiting, depth + 1))
      case If(_, command) =>
        hasHardOutbound(command, pool, visiting, depth + 1)
      case IfWithElse(i, orElse) =>
        hasHardOutbound(i, pool, visiting, depth + 1) ||
          hasHardOutbound(orElse, pool, visiting, depth + 1)
      case Loop(inner, _) =>
        hasHardOutbound(inner, pool, visiting, depth + 1)
      case ExecutableCommand(_, command) =>
        hasHardOutbound(command, pool, visiting, depth + 1)
      case ThenSaveTo(command, _) =>
        hasHardOutbound(command, pool, visiting, depth + 1)
      case IgnoreError(command) =>
        hasHardOutbound(command, pool, visiting, depth + 1)
      case GoTo(stepId) =>
        lookupHard(stepId, pool, visiting, depth)
      case OneByOne(stepIds, _) =>
        stepIds.exists(lookupHard(_, pool, visiting, depth))
      case RandomGoto(stepIds, _) =>
        stepIds.exists(lookupHard(_, pool, visiting, depth))
      case LoopGoto(stepIds, _, _) =>
        stepIds.exists(lookupHard(_, pool, visiting, depth))
      case leaf: Command[_] =>
        isHardLeaf(leaf)
      case _ =>
        true
    }
  }

  private def lookupHard(
    stepId: Long,
    pool: StepPool,
    visiting: mutable.Set[Long],
    depth: Int,
  ): Boolean =
    pool.getById(stepId) match {
      case None => true
      case Some(step) => hasHardOutbound(step, pool, visiting, depth + 1)
    }

  /** 文本「回复」为软，发图/语音为硬 */
  private[llm] def isHardSendType(t: SendMessage.Type): Boolean =
    t != SendMessage.SEND_TEXT

  /** 叶子指令：硬外发 / 未知 → true；纯发话与无外发副作用 → false */
  private[llm] def isHardLeaf(command: Command[_]): Boolean =
    command match {
      case SendMessage(t, _) => isHardSendType(t)
      case _: VarOpt | _: VarDel | _: CatchParameters | _: RenderStrTemplate => false
      case _: Waiting | _: RandomNumber | _: RollEveryThing => false
      case c
          if (c eq DoNoting) || (c eq BreakDirectly) || (c eq BreakAsUnMatched) =>
        false
      case _: RunLambda | _: Ask | _: SendTTSMessage | _: SendVideo => true
      case _: ShareMusic | _: ShareURL | _: ShareLocation | _: ShareContact => true
      case _: Poke | _: GroupWholeBan | _: BanSomeOneInGroup | _: RunTaskNow => true
      case _: ShellLikeCommand => true
      case _: ShellLikeShortcut[?] => true
      case c if (c eq Shake) || (c eq QQRPS) || (c eq QQDice) || (c eq WhatICanDo) =>
        true
      case _ => true
    }
}
